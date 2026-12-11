import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

// Coordinates persistent subscriptions, membership checks and notification delivery.
public class SubscriptionService {
    private final JDA jda;
    private final SubscriptionStore store;
    private final WeatherScheduler scheduler;
    private final NotificationService notifications;
    private final Set<Long> delivering = ConcurrentHashMap.newKeySet();
    private final Map<Long, Instant> retryAfter = new ConcurrentHashMap<>();
    private final Map<String, Long> canceledAt = new ConcurrentHashMap<>();
    private volatile Instant nextMembershipCheck = Instant.EPOCH;

    public SubscriptionService(JDA jda, SubscriptionStore store,
                               WeatherScheduler scheduler, NotificationService notifications) {
        this.jda = jda;
        this.store = store;
        this.scheduler = scheduler;
        this.notifications = notifications;
    }

    public void start() {
        scheduler.start(this::sendTest, this::poll);
    }

    public synchronized boolean subscribe(WeatherJob job) throws SQLException {
        if (wasCanceled(job)) {
            return false;
        }
        WeatherJob existing = store.find(job.userId());
        if (existing != null && existing.jobId() >= job.jobId()) {
            return false;
        }
        store.save(job);
        retryAfter.remove(job.userId());
        return true;
    }

    public synchronized boolean scheduleTest(WeatherJob job) {
        if (wasCanceled(job)) {
            return false;
        }
        scheduler.schedule(job);
        return true;
    }

    // One subscription per user, tied to the server where /form was submitted.
    public synchronized boolean unsubscribe(long userId) throws SQLException {
        WeatherJob job = store.find(userId);
        boolean removed = job != null && store.delete(job);
        cancelJobs(userId, 0);
        return removed;
    }

    public synchronized void memberRemoved(long userId, long guildId) {
        cancelJobs(userId, guildId);
        try {
            WeatherJob job = store.find(userId);
            if (job != null && job.guildId() == guildId && store.delete(job)) {
                sendDepartureNotice(userId);
            }
        } catch (SQLException e) {
            // The periodic membership check will retry if the database was unavailable.
            e.printStackTrace();
        }
    }

    private synchronized void removeMissingMember(WeatherJob job) throws SQLException {
        // A late REST response must not delete a replacement subscription.
        if (store.delete(job)) {
            cancelJobs(job.userId(), job.guildId());
            sendDepartureNotice(job.userId());
        }
    }

    private void cancelJobs(long userId, long guildId) {
        canceledAt.put(userId + ":" + guildId, System.currentTimeMillis());
        scheduler.cancelForUser(userId, guildId);
        retryAfter.remove(userId);
    }

    private boolean wasCanceled(WeatherJob job) {
        // Discord snowflakes contain the creation time of the form submission.
        long submittedAt = submittedAt(job.jobId());
        long manual = canceledAt.getOrDefault(job.userId() + ":0", 0L);
        long departure = canceledAt.getOrDefault(job.userId() + ":" + job.guildId(), 0L);
        return submittedAt <= Math.max(manual, departure);
    }

    private static long submittedAt(long jobId) {
        return (jobId >>> 22) + 1420070400000L;
    }

    public void requestMembershipCheck() {
        nextMembershipCheck = Instant.EPOCH;
    }

    private void sendDepartureNotice(long userId) {
        notifications.sendDM(userId, "You have been unsubscribed from WeatherBuddy because "
                        + "you left or were removed from the server where you subscribed. "
                        + "You can subscribe again with `/form` after joining a server with WeatherBuddy.")
                .whenComplete((message, error) -> {
                    if (error != null) {
                        System.err.println("Could not send departure notice to " + userId);
                    }
                });
    }

    // Check Discord directly, rather than trusting the local member cache.
    // Only a definitive unknown-member/user response means the user has left.
    public CompletableFuture<Boolean> isMember(long userId, long guildId, long jobId) {
        Guild guild = jda.getGuildById(guildId);
        if (guild == null || jda.getStatus() != JDA.Status.CONNECTED) {
            return CompletableFuture.failedFuture(new IllegalStateException("Server unavailable."));
        }
        try {
            return guild.retrieveMemberById(userId).useCache(false).submit()
                    .handle((member, error) -> {
                        if (error == null) {
                            // A later join time also detects leaving and rejoining while offline.
                            return !member.hasTimeJoined()
                                    || member.getTimeJoined().toInstant().toEpochMilli() <= submittedAt(jobId);
                        }
                        Throwable cause = NotificationService.unwrapError(error);
                        if (cause instanceof ErrorResponseException exception
                                && (exception.getErrorResponse() == ErrorResponse.UNKNOWN_MEMBER
                                || exception.getErrorResponse() == ErrorResponse.UNKNOWN_USER)) {
                            return false;
                        }
                        throw new java.util.concurrent.CompletionException(cause);
                    });
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    // Called by the existing scheduler every second.
    private void poll() {
        if (jda.getStatus() != JDA.Status.CONNECTED) {
            // Reconcile immediately after the connection returns.
            nextMembershipCheck = Instant.EPOCH;
            return;
        }
        Instant now = Instant.now();
        try {
            if (!now.isBefore(nextMembershipCheck)) {
                nextMembershipCheck = now.plusSeconds(300);
                reconcileMembership();
            }
            for (WeatherJob job : store.due(now)) {
                if (now.isBefore(retryAfter.getOrDefault(job.userId(), Instant.EPOCH))) {
                    continue;
                }
                if (delivering.add(job.userId())) {
                    deliverSubscription(job);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void reconcileMembership() throws SQLException {
        for (WeatherJob job : store.all()) {
            isMember(job.userId(), job.guildId(), job.jobId()).whenComplete((member, error) -> {
                if (error == null && !member) {
                    try {
                        removeMissingMember(job);
                    } catch (SQLException e) {
                        e.printStackTrace();
                    }
                }
                // Network errors or unavailable servers never cause deletion.
            });
        }
    }

    private void deliverSubscription(WeatherJob job) {
        isMember(job.userId(), job.guildId(), job.jobId()).whenComplete((member, error) -> {
            if (error != null) {
                // Avoid hammering Discord if a membership request temporarily fails.
                retryAfter.put(job.userId(), Instant.now().plusSeconds(60));
                delivering.remove(job.userId());
                return;
            }
            try {
                if (!member) {
                    removeMissingMember(job);
                } else if (isCurrent(job)) {
                    ZoneId zone = ZoneId.of(job.location().timezone());
                    // Catch up if today's notification was missed; skip older days.
                    if (job.dueAt().atZone(zone).toLocalDate().isBefore(Instant.now().atZone(zone).toLocalDate())) {
                        // Skip stale days, but still deliver once if today is selected and due.
                        Instant startOfToday = Instant.now().atZone(zone).toLocalDate()
                                .atStartOfDay(zone).toInstant();
                        Instant next = WeatherScheduler.nextDelivery(startOfToday.minusNanos(1),
                                job.notificationTime(), job.notificationDays(), job.location().timezone());
                        store.advance(job, next);
                    } else {
                        notifications.sendWeatherDM(job, () -> isCurrent(job))
                                .whenComplete((ignored, deliveryError) -> finishDelivery(job, deliveryError));
                        return;
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
                retryAfter.put(job.userId(), Instant.now().plusSeconds(60));
            }
            delivering.remove(job.userId());
        });
    }

    private boolean isCurrent(WeatherJob job) {
        try {
            WeatherJob current = store.find(job.userId());
            return !wasCanceled(job) && current != null && current.jobId() == job.jobId()
                    && current.dueAt().equals(job.dueAt());
        } catch (SQLException e) {
            throw new java.util.concurrent.CompletionException(e);
        }
    }

    private void finishDelivery(WeatherJob job, Throwable error) {
        try {
            if (error != null && !(NotificationService.unwrapError(error) instanceof CancellationException)) {
                System.err.println("Weather delivery failed for user " + job.userId());
                NotificationService.unwrapError(error).printStackTrace();
            }
            // Advance even if the DM failed, so blocked DMs do not cause repeated attempts.
            // A conditional update cannot change a replacement or deleted subscription.
            advance(job);
        } catch (SQLException e) {
            e.printStackTrace();
            retryAfter.put(job.userId(), Instant.now().plusSeconds(60));
        } finally {
            delivering.remove(job.userId());
        }
    }

    private void advance(WeatherJob job) throws SQLException {
        Instant next = WeatherScheduler.nextDelivery(Instant.now(), job.notificationTime(),
                job.notificationDays(), job.location().timezone());
        store.advance(job, next);
        retryAfter.remove(job.userId());
    }

    public enum OnDemandResult {
        SENT, NO_SUBSCRIPTION, BUSY
    }

    // Send a forecast using saved preferences without advancing next_run_at.
    public CompletableFuture<OnDemandResult> sendOnDemand(long userId) {
        // Share the recurring delivery guard to prevent overlapping requests.
        if (!delivering.add(userId)) {
            return CompletableFuture.completedFuture(OnDemandResult.BUSY);
        }

        try {
            WeatherJob job = store.find(userId);
            if (job == null) {
                delivering.remove(userId);
                return CompletableFuture.completedFuture(OnDemandResult.NO_SUBSCRIPTION);
            }

            return isMember(userId, job.guildId(), job.jobId()).thenCompose(member -> {
                if (!member) {
                    try {
                        removeMissingMember(job);
                        return CompletableFuture.completedFuture(OnDemandResult.NO_SUBSCRIPTION);
                    } catch (SQLException e) {
                        return CompletableFuture.<OnDemandResult>failedFuture(e);
                    }
                }
                if (!isCurrent(job)) {
                    return CompletableFuture.<OnDemandResult>failedFuture(
                            new CancellationException("Subscription changed."));
                }
                return notifications.sendWeatherDM(job, () -> isCurrent(job))
                        .thenApply(ignored -> OnDemandResult.SENT);
            }).whenComplete((result, error) -> delivering.remove(userId));
        } catch (Exception e) {
            delivering.remove(userId);
            return CompletableFuture.failedFuture(e);
        }
    }

    private CompletableFuture<Void> sendTest(WeatherJob job) {
        return isMember(job.userId(), job.guildId(), job.jobId()).thenCompose(member -> {
            if (!member || wasCanceled(job)) {
                return CompletableFuture.failedFuture(new CancellationException("Test canceled."));
            }
            return notifications.sendWeatherDM(job, () -> !wasCanceled(job));
        });
    }
}
