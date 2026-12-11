import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

public class UnsubscribeFeedback {
    public static final int MAX_FILES = 100;
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter
            .ofPattern("uuuu-MM-dd_HH-mm-ss-SSS'Z'").withZone(ZoneOffset.UTC);
    private final Path folder;
    private final int limit;

    public UnsubscribeFeedback(Path database, int limit) throws IOException {
        if (limit < 1) {
            throw new IllegalArgumentException("Feedback file limit must be positive.");
        }
        this.folder = database.toAbsolutePath().getParent().resolve("unsub");
        this.limit = limit;
        Files.createDirectories(folder);
        trim(limit);
    }

    public synchronized void save(String displayName, Instant time, String reason) throws IOException {
        if (reason == null || reason.isBlank()) {
            return;
        }
        // Strip path separators, control characters and Windows-invalid punctuation.
        String safeName = displayName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").strip();
        if (safeName.isBlank()) {
            safeName = "user";
        }
        // Discord display names are short. The UUID handles same-millisecond collisions.
        String name = "feedback_" + FILE_TIME.format(time) + "_" + safeName + "_" + UUID.randomUUID() + ".txt";
        trim(limit - 1);
        Files.writeString(folder.resolve(name), reason, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    // This folder is dedicated to feedback. Keep the newest regular .txt files.
    // Never follow symlinks or delete directories or non-text files.
    private void trim(int maximum) throws IOException {
        List<Path> files = new ArrayList<>();
        Map<Path, FileTime> modified = new HashMap<>();
        try (var entries = Files.newDirectoryStream(folder, "*.txt")) {
            for (Path file : entries) {
                if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    files.add(file);
                    modified.put(file, Files.getLastModifiedTime(file));
                }
            }
        }
        files.sort(Comparator.comparing((Path path) -> modified.get(path))
                .thenComparing(path -> path.getFileName().toString()));
        for (int i = 0; i < files.size() - maximum; i++) {
            Files.delete(files.get(i));
        }
    }
}
