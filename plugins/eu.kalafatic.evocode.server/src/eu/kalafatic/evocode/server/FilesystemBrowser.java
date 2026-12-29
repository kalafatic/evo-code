package eu.kalafatic.evocode.server;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Server-side filesystem browsing used by the web folder picker and workspace root
 * validation. This is the authoritative path-resolution logic for the HTTP API; it is
 * intentionally independent of NanoHTTPD so it can be tested directly.
 */
public final class FilesystemBrowser {

    /** Bound on directory entries returned in one listing. */
    public static final int MAX_ENTRIES = 2000;

    private FilesystemBrowser() {
    }

    public record Entry(String name, String path, boolean hidden) {
    }

    public record Listing(Path path, Path parent, String home, List<Entry> entries,
                          boolean truncated) {
    }

    /**
     * Expands {@code ~} and resolves relative paths against the user home so the web
     * dialog behaves like a desktop folder picker.
     */
    public static Path expand(String value) {
        String trimmed = value == null ? "" : value.trim();
        String home = System.getProperty("user.home", ".");
        if (trimmed.equals("~")) {
            return Path.of(home).toAbsolutePath().normalize();
        }
        if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
            trimmed = home + trimmed.substring(1);
        }
        Path path = Path.of(trimmed);
        if (!path.isAbsolute()) {
            path = Path.of(home).resolve(path);
        }
        return path.toAbsolutePath().normalize();
    }

    /** Validates that the path exists and is a readable directory. */
    public static Path requireDirectory(Path path, String label) {
        if (!Files.exists(path)) {
            throw new IllegalArgumentException(label + " does not exist: " + path);
        }
        if (!Files.isDirectory(path)) {
            throw new IllegalArgumentException(label + " is not a folder: " + path);
        }
        if (!Files.isReadable(path)) {
            throw new IllegalArgumentException(label + " is not readable: " + path);
        }
        return path;
    }

    /** Creates a directory (including parents). */
    public static Path createDirectory(String value) throws IOException {
        Path path = expand(value);
        Files.createDirectories(path);
        return path;
    }

    /** Lists the immediate subdirectories of {@code dir}, sorted case-insensitively. */
    public static Listing list(Path dir) throws IOException {
        requireDirectory(dir, "Folder");
        List<Path> dirs = new ArrayList<>();
        boolean truncated = false;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                if (!Files.isDirectory(entry)) {
                    continue;
                }
                if (dirs.size() >= MAX_ENTRIES) {
                    truncated = true;
                    break;
                }
                dirs.add(entry);
            }
        }
        dirs.sort(Comparator.comparing(path -> path.getFileName().toString()
                .toLowerCase(Locale.ROOT)));
        List<Entry> entries = new ArrayList<>(dirs.size());
        for (Path entry : dirs) {
            String name = entry.getFileName().toString();
            entries.add(new Entry(name, entry.toString(), name.startsWith(".")));
        }
        return new Listing(dir, dir.getParent(), System.getProperty("user.home", ""),
                List.copyOf(entries), truncated);
    }
}
