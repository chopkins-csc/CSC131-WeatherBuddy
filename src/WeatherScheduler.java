import java.time.Instant;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

public class WeatherScheduler {

    // Only temporary one-time test jobs are stored in memory.
    private final Map<Long, WeatherJob> pendingJobs = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean started = new AtomicBoolean(false);

    public void start(Function<WeatherJob, CompletableFuture<Void>> deliveryHandler,
                      Runnable subscriptionPoll) {
        if (!started.compareAndSet(false, true)) {
            return;
        }

        scheduler.scheduleWithFixedDelay(
                () -> {
                    checkDueJobs(deliveryHandler);
                    try {
                        subscriptionPoll.run();
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                }, 0, 1, TimeUnit.SECONDS);
        System.out.println("Weather scheduler started.");
    }

    public void schedule(WeatherJob job) {
        if (pendingJobs.putIfAbsent(job.jobId(), job) != null) {
            throw new IllegalStateException("This notification is already scheduled.");
        }
        System.out.println("[Scheduler] New weather notification: " + job.jobId()
                + " | Due at: " + job.dueAt());
    }

    private void checkDueJobs(
            Function<WeatherJob, CompletableFuture<Void>> deliveryHandler) {
        try {
            Instant now = Instant.now();
            for (WeatherJob job : pendingJobs.values()) {
                if (job.dueAt().isAfter(now)) {
                    continue;
                }

                // Atomically claim the pending job before dispatching it.
                if (!pendingJobs.remove(job.jobId(), job)) {
                    continue;
                }

                System.out.println("[Scheduler] Dispatching job " + job.jobId());
                dispatch(job, deliveryHandler);
            }
        } catch (Exception e) {
            // Keep the periodic task alive after an unexpected exception.
            System.err.println("[Scheduler] Error while checking due jobs.");
            e.printStackTrace();
        }
    }

    // Start delivery and log its result without blocking the scheduler.
    private void dispatch(WeatherJob job,
                          Function<WeatherJob, CompletableFuture<Void>> deliveryHandler) {
        try {
            CompletableFuture<Void> delivery = deliveryHandler.apply(job);
            delivery.whenComplete((ignored, error) -> {
                if (error == null) {
                    System.out.println("[Scheduler] Successfully delivered job " + job.jobId());
                } else {
                    logFailure(job, error);
                }
            });
        } catch (Exception e) {
            logFailure(job, e);
        }
    }

    private void logFailure(WeatherJob job, Throwable error) {
        System.err.println("[Scheduler] Failed to deliver job " + job.jobId());
        error.printStackTrace();
    }

    public void cancelForUser(long userId, long guildId) {
        for (WeatherJob job : pendingJobs.values()) {
            if (job.userId() == userId && (guildId == 0 || job.guildId() == guildId)) {
                pendingJobs.remove(job.jobId(), job);
            }
        }
    }

    // Find the next selected local calendar day, not now + 24 hours.
    // Java shifts nonexistent DST times forward and uses the earlier overlap offset.
    public static Instant nextDelivery(Instant after, LocalTime time,
                                       List<DayOfWeek> days, String timezone) {
        if (days.isEmpty()) {
            throw new IllegalArgumentException("Select at least one day.");
        }
        ZoneId zone = ZoneId.of(timezone);
        LocalDate today = after.atZone(zone).toLocalDate();
        for (int offset = 0; offset <= 7; offset++) {
            LocalDate date = today.plusDays(offset);
            if (days.contains(date.getDayOfWeek())) {
                Instant candidate = date.atTime(time).atZone(zone).toInstant();
                if (candidate.isAfter(after)) {
                    return candidate;
                }
            }
        }
        throw new IllegalStateException("No next delivery found.");
    }

    public int getPendingJobCount() {
        return pendingJobs.size();
    }

    public void shutdown() {
        scheduler.shutdown();
        System.out.println("Weather scheduler stopped.");
    }
}
