import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

public record WeatherJob(
        long jobId,
        long userId,
        long guildId,
        Location location,
        LocalTime notificationTime,
        List<DayOfWeek> notificationDays,
        String units,
        Instant dueAt
) {
    public WeatherJob {
        // Keep an independent, immutable copy of the selected days.
        notificationDays = List.copyOf(notificationDays);
        if (notificationDays.isEmpty()) {
            throw new IllegalArgumentException("Select at least one notification day.");
        }
    }

    public String daysLabel() {
        return formatDays(notificationDays);
    }

    public static String formatDays(List<DayOfWeek> days) {
        StringJoiner label = new StringJoiner(", ");
        int count = 0;
        // Always display days in Monday-to-Sunday order.
        for (DayOfWeek day : DayOfWeek.values()) {
            if (days.contains(day)) {
                label.add(day.getDisplayName(TextStyle.SHORT, Locale.US));
                count++;
            }
        }
        if (count == 7) {
            return "Every day";
        }
        return label.toString();
    }
}
