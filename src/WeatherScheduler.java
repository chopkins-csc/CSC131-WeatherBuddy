import java.time.Instant;
import java.time.LocalTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class WeatherScheduler {

    // Temporary in-memory storage.
    // Eventually, this will be replaced by a database.
    private final Map<Long, Job> pendingJobs =
            new ConcurrentHashMap<>();

    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor();

    private final AtomicBoolean started =
            new AtomicBoolean(false);

    // ---------- Scheduled Job ----------

    public record Job(
            long jobId,
            long userId,
            WeatherService.Location location,
            LocalTime notificationTime,
            String units,
            Instant dueAt
    ) {}

    // ---------- Start Scheduler ----------

    public void start(Consumer<Job> deliveryHandler) {

        // Prevent the scheduler from being started twice.
        if (!started.compareAndSet(false, true)) {
            return;
        }

        // Check for due notifications once every second.
        scheduler.scheduleWithFixedDelay(
                () -> checkDueJobs(deliveryHandler),
                0,
                1,
                TimeUnit.SECONDS
        );

        System.out.println("Weather scheduler started.");
    }

    // ---------- Schedule Notification ----------

    public void schedule(Job job) {

        // Prevent duplicate jobs from being scheduled.
        if (pendingJobs.putIfAbsent(job.jobId(), job) != null) {

            throw new IllegalStateException(
                    "This notification is already scheduled."
            );
        }

        System.out.println(
                "[Scheduler] New weather notification:"
                        + "\n  Job ID: " + job.jobId()
                        + "\n  User ID: " + job.userId()
                        + "\n  Location: " + job.location().name()
                        + "\n  Due at: " + job.dueAt()
        );
    }

    // ---------- Check for Due Notifications ----------

    private void checkDueJobs(Consumer<Job> deliveryHandler) {

        try {

            Instant now = Instant.now();

            for (Job job : pendingJobs.values()) {

                // Skip notifications that are not due yet.
                if (job.dueAt().isAfter(now)) {
                    continue;
                }

                // Atomically claim and remove the job.
                // This prevents it from being dispatched twice.
                if (!pendingJobs.remove(job.jobId(), job)) {
                    continue;
                }

                System.out.println(
                        "[Scheduler] Dispatching job "
                                + job.jobId()
                                + " for user "
                                + job.userId()
                );

                try {

                    // The handler starts delivery asynchronously.
                    // The scheduler does not wait for network requests.
                    deliveryHandler.accept(job);

                } catch (Exception e) {

                    System.err.println(
                            "[Scheduler] Failed to dispatch job "
                                    + job.jobId()
                    );

                    e.printStackTrace();
                }
            }

        } catch (Exception e) {

            // Prevent an unexpected exception from stopping
            // future scheduler cycles.
            System.err.println(
                    "[Scheduler] Error while checking due jobs."
            );

            e.printStackTrace();
        }
    }

    // ---------- Scheduler Information ----------

    public int getPendingJobCount() {

        return pendingJobs.size();
    }

    // ---------- Shutdown ----------

    public void shutdown() {

        scheduler.shutdown();

        System.out.println("Weather scheduler stopped.");
    }
}