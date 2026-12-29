package eu.kalafatic.evocode.tests.server;

import eu.kalafatic.evocode.server.FilesystemBrowser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Server-side folder browsing used by the web workspace picker. */
class FilesystemBrowserTest {

    @TempDir
    Path temp;

    @Test
    void listsOnlyDirectoriesSortedAndMarksHidden() throws Exception {
        Files.createDirectories(temp.resolve("zeta"));
        Files.createDirectories(temp.resolve("Alpha"));
        Files.createDirectories(temp.resolve(".config"));
        Files.writeString(temp.resolve("file.txt"), "x");

        FilesystemBrowser.Listing listing = FilesystemBrowser.list(temp);
        List<String> names = listing.entries().stream()
                .map(FilesystemBrowser.Entry::name).toList();
        assertEquals(List.of(".config", "Alpha", "zeta"), names);
        assertTrue(listing.entries().get(0).hidden());
        assertFalse(listing.entries().get(1).hidden());
        assertEquals(temp, listing.path());
    }

    @Test
    void expandSupportsHomeAndRelativePaths() {
        String home = System.getProperty("user.home");
        assertEquals(Path.of(home).toAbsolutePath().normalize(),
                FilesystemBrowser.expand("~"));
        assertEquals(Path.of(home).resolve("projects").toAbsolutePath().normalize(),
                FilesystemBrowser.expand("projects"));
    }

    @Test
    void requireDirectoryRejectsFilesAndMissingPaths() throws Exception {
        Path file = temp.resolve("file.txt");
        Files.writeString(file, "x");
        assertThrows(IllegalArgumentException.class,
                () -> FilesystemBrowser.requireDirectory(file, "Root"));
        assertThrows(IllegalArgumentException.class,
                () -> FilesystemBrowser.requireDirectory(temp.resolve("missing"), "Root"));
        assertEquals(temp, FilesystemBrowser.requireDirectory(temp, "Root"));
    }

    @Test
    void createDirectoryCreatesNestedFolders() throws Exception {
        Path created = FilesystemBrowser.createDirectory(
                temp.resolve("a/b/c").toString());
        assertTrue(Files.isDirectory(created));
    }
}
