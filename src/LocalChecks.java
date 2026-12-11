import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

// Run with Java 21. No Discord token or network needed.
public class LocalChecks {
    private static int passed;

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError(name);
        }
        passed++;
        System.out.println("PASS: " + name);
    }

    public static void main(String[] args) throws Exception {
        List<DayOfWeek> weekdays = List.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY,
                DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);
        String zone = "America/Los_Angeles";
        LocalTime time = LocalTime.of(7, 15);
        check(WeatherScheduler.nextDelivery(Instant.parse("2026-12-11T16:00:00Z"), time, weekdays, zone)
                .equals(Instant.parse("2026-12-14T15:15:00Z")), "Friday to Monday");
        check(WeatherScheduler.nextDelivery(Instant.parse("2026-12-11T14:00:00Z"), time, weekdays, zone)
                .equals(Instant.parse("2026-12-11T15:15:00Z")), "Same day before delivery");
        check(WeatherScheduler.nextDelivery(Instant.parse("2026-12-11T15:15:00Z"), time, weekdays, zone)
                .equals(Instant.parse("2026-12-14T15:15:00Z")), "Exact time does not repeat");
        check(WeatherScheduler.nextDelivery(Instant.parse("2026-03-07T15:15:00Z"), time,
                List.of(DayOfWeek.SUNDAY), zone).equals(Instant.parse("2026-03-08T14:15:00Z")), "Spring DST");
        check(WeatherScheduler.nextDelivery(Instant.parse("2026-10-31T14:15:00Z"), time,
                List.of(DayOfWeek.SUNDAY), zone).equals(Instant.parse("2026-11-01T15:15:00Z")), "Fall DST");
        check(WeatherScheduler.nextDelivery(Instant.parse("2026-03-08T08:00:00Z"), LocalTime.of(2, 15),
                List.of(DayOfWeek.SUNDAY), zone).equals(Instant.parse("2026-03-08T10:15:00Z")), "DST gap shifts forward");
        check(WeatherScheduler.nextDelivery(Instant.parse("2026-11-01T08:30:00Z"), LocalTime.of(1, 15),
                List.of(DayOfWeek.SUNDAY), zone).equals(Instant.parse("2026-11-08T09:15:00Z")), "DST overlap sends once");
        Instant now = Instant.parse("2026-12-11T16:00:00Z");
        for (int mask = 1; mask < 128; mask++) {
            List<DayOfWeek> days = new ArrayList<>();
            for (DayOfWeek day : DayOfWeek.values()) {
                if ((mask & (1 << (day.getValue() - 1))) != 0) {
                    days.add(day);
                }
            }
            Instant next = WeatherScheduler.nextDelivery(now, time, days, zone);
            var local = next.atZone(ZoneId.of(zone));
            if (!next.isAfter(now) || !days.contains(local.getDayOfWeek()) || !local.toLocalTime().equals(time)) {
                throw new AssertionError("Invalid day combination: " + days);
            }
        }
        check(true, "All 127 nonempty day combinations");

        Path folder = Files.createTempDirectory("weatherbuddy-test-");
        Path db = folder.resolve("weatherbuddy.db");
        UnsubscribeFeedback feedback = new UnsubscribeFeedback(db, 100);
        Path unsub = folder.resolve("unsub");
        Files.writeString(unsub.resolve("keep.bin"), "not feedback");
        for (int i = 0; i < 105; i++) {
            feedback.save("Name/\\:*?", now.plusMillis(i), "Reason " + i);
        }
        try (var files = Files.list(unsub)) {
            check(files.filter(p -> p.toString().endsWith(".txt")).count() == 100, "100-file cap");
        }
        check(Files.exists(unsub.resolve("keep.bin")), "Non-text file preserved");
        feedback.save("Same Name", now, "First");
        feedback.save("Same Name", now, "Second");
        try (var files = Files.list(unsub)) {
            check(files.filter(p -> p.getFileName().toString().contains("Same Name")).count() == 2,
                    "Same-name timestamp collisions prevented");
        }
        feedback.save("Blank", now, "   ");
        try (var files = Files.list(unsub)) {
            check(files.noneMatch(p -> p.getFileName().toString().contains("Blank")), "Blank feedback optional");
        }
        new UnsubscribeFeedback(db, 2);
        try (var files = Files.list(unsub)) {
            check(files.filter(p -> p.toString().endsWith(".txt")).count() == 2, "Reduced cap applies at restart");
        }

        Location location = new Location("Boston, Massachusetts", 42.36, -71.05, "02108", "America/New_York", "Suffolk");
        WeatherJob job = new WeatherJob(1, 10, 20, location, time, weekdays, "F", Instant.now());
        WeatherScheduler scheduler = new WeatherScheduler();
        AtomicInteger deliveries = new AtomicInteger();
        CountDownLatch delivered = new CountDownLatch(1);
        scheduler.schedule(job);
        scheduler.schedule(new WeatherJob(2, 11, 20, location, time, weekdays, "F", Instant.now().plusSeconds(60)));
        scheduler.cancelForUser(11, 20);
        scheduler.start(j -> {
            deliveries.incrementAndGet();
            delivered.countDown();
            return CompletableFuture.completedFuture(null);
        }, () -> {});
        try {
            check(delivered.await(4, TimeUnit.SECONDS), "Due one-time test dispatched");
            Thread.sleep(1100);
            check(deliveries.get() == 1 && scheduler.getPendingJobCount() == 0, "Canceled test and no duplicate dispatch");
        } finally {
            scheduler.shutdown();
        }
        try {
            Class.forName("org.sqlite.JDBC");
            SubscriptionStore store = new SubscriptionStore(db);
            store.save(job);
            SubscriptionStore reopened = new SubscriptionStore(db);
            check(reopened.find(10).location().zipCode().equals("02108"), "SQLite restart and ZIP preservation");
            WeatherJob replacement = new WeatherJob(3, 10, 20, location, time, weekdays, "C", now);
            store.save(replacement);
            check(!store.delete(job) && !store.advance(job, now), "Stale revision cannot delete or advance replacement");
            check(store.due(now).size() == 1 && store.delete(replacement) && reopened.find(10) == null,
                    "Due lookup and persistent unsubscribe");
        } catch (ClassNotFoundException e) {
            System.out.println("SKIP: SQLite JDBC driver not on classpath.");
        }
        System.out.println(passed + " checks passed.");
    }
}
