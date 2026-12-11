import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

// The only class that knows how subscriptions are stored in SQLite.
public class SubscriptionStore {
    private final String url;

    public SubscriptionStore(Path database) throws Exception {
        Path path = database.toAbsolutePath();
        Files.createDirectories(path.getParent());
        Class.forName("org.sqlite.JDBC");
        url = "jdbc:sqlite:" + path;
        try (Connection connection = open(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS subscriptions (
                        user_id INTEGER PRIMARY KEY,
                        guild_id INTEGER NOT NULL,
                        revision INTEGER NOT NULL,
                        name TEXT NOT NULL,
                        latitude REAL NOT NULL,
                        longitude REAL NOT NULL,
                        zip_code TEXT,
                        timezone TEXT NOT NULL,
                        county TEXT NOT NULL,
                        notification_time TEXT NOT NULL,
                        days TEXT NOT NULL,
                        units TEXT NOT NULL,
                        next_run_at INTEGER NOT NULL
                    )
                    """);
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS due_index ON subscriptions(next_run_at)");
        }
    }

    private Connection open() throws SQLException {
        Connection connection = DriverManager.getConnection(url);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 5000");
            return connection;
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
    }

    public synchronized void save(WeatherJob job) throws SQLException {
        String sql = """
                INSERT INTO subscriptions VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(user_id) DO UPDATE SET
                    guild_id=excluded.guild_id, revision=excluded.revision,
                    name=excluded.name, latitude=excluded.latitude, longitude=excluded.longitude,
                    zip_code=excluded.zip_code, timezone=excluded.timezone, county=excluded.county,
                    notification_time=excluded.notification_time, days=excluded.days,
                    units=excluded.units, next_run_at=excluded.next_run_at
                """;
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            Location location = job.location();
            statement.setLong(1, job.userId());
            statement.setLong(2, job.guildId());
            statement.setLong(3, job.jobId());
            statement.setString(4, location.name());
            statement.setDouble(5, location.lat());
            statement.setDouble(6, location.lon());
            statement.setString(7, location.zipCode());
            statement.setString(8, location.timezone());
            statement.setString(9, location.county());
            statement.setString(10, job.notificationTime().toString());
            StringJoiner days = new StringJoiner(",");
            for (DayOfWeek day : job.notificationDays()) {
                days.add(day.name());
            }
            statement.setString(11, days.toString());
            statement.setString(12, job.units());
            statement.setLong(13, job.dueAt().toEpochMilli());
            statement.executeUpdate();
        }
    }

    public synchronized WeatherJob find(long userId) throws SQLException {
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM subscriptions WHERE user_id = ?")) {
            statement.setLong(1, userId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? read(result) : null;
            }
        }
    }

    public synchronized List<WeatherJob> all() throws SQLException {
        return query("SELECT * FROM subscriptions", null);
    }

    public synchronized List<WeatherJob> due(Instant now) throws SQLException {
        return query("SELECT * FROM subscriptions WHERE next_run_at <= ? ORDER BY next_run_at", now);
    }

    private List<WeatherJob> query(String sql, Instant now) throws SQLException {
        List<WeatherJob> jobs = new ArrayList<>();
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(sql)) {
            if (now != null) {
                statement.setLong(1, now.toEpochMilli());
            }
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    jobs.add(read(result));
                }
            }
        }
        return jobs;
    }

    private WeatherJob read(ResultSet result) throws SQLException {
        Location location = new Location(result.getString("name"), result.getDouble("latitude"),
                result.getDouble("longitude"), result.getString("zip_code"),
                result.getString("timezone"), result.getString("county"));
        List<DayOfWeek> days = new ArrayList<>();
        for (String day : result.getString("days").split(",")) {
            days.add(DayOfWeek.valueOf(day));
        }
        return new WeatherJob(result.getLong("revision"), result.getLong("user_id"),
                result.getLong("guild_id"), location, LocalTime.parse(result.getString("notification_time")),
                days, result.getString("units"), Instant.ofEpochMilli(result.getLong("next_run_at")));
    }

    // Revision protects a newer subscription from a stale membership check or delivery.
    public synchronized boolean delete(WeatherJob job) throws SQLException {
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM subscriptions WHERE user_id = ? AND revision = ?")) {
            statement.setLong(1, job.userId());
            statement.setLong(2, job.jobId());
            return statement.executeUpdate() == 1;
        }
    }

    public synchronized boolean advance(WeatherJob job, Instant next) throws SQLException {
        try (Connection connection = open(); PreparedStatement statement = connection.prepareStatement(
                "UPDATE subscriptions SET next_run_at = ? WHERE user_id = ? AND revision = ? AND next_run_at = ?")) {
            statement.setLong(1, next.toEpochMilli());
            statement.setLong(2, job.userId());
            statement.setLong(3, job.jobId());
            statement.setLong(4, job.dueAt().toEpochMilli());
            return statement.executeUpdate() == 1;
        }
    }
}
