package eu.kalafatic.evocode.tests.javatoo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.kalafatic.evocode.java.tooling.pde.BundleManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

/** OSGi manifest parsing: version ranges contain commas that must not split clauses. */
class BundleManifestParsingTest {

    @TempDir
    Path temp;

    @Test
    void commasInsideQuotedVersionRangesDoNotSplitClauses() throws Exception {
        Path manifest = temp.resolve("MANIFEST.MF");
        Files.writeString(manifest, """
                Manifest-Version: 1.0
                Bundle-ManifestVersion: 2
                Bundle-SymbolicName: example.bundle;singleton:=true
                Bundle-Version: 1.0.0
                Require-Bundle: org.eclipse.core.runtime;bundle-version="[3.0.0,4.0.0)",
                 org.eclipse.ui;bundle-version="[3.0.0,4.0.0)"
                Import-Package: org.osgi.framework;version="[1.10.0,2.0.0)",
                 org.eclipse.core.resources;version="[3.20.0,4.0.0)"
                Export-Package: example.api;version="1.0.0"
                """);
        BundleManifest parsed = new BundleManifest(manifest);
        assertEquals("example.bundle", parsed.symbolicName());
        assertEquals(2, parsed.requireBundle().size(), parsed.requireBundle().toString());
        assertEquals("org.eclipse.core.runtime", parsed.requireBundle().get(0));
        assertEquals("org.eclipse.ui", parsed.requireBundle().get(1));
        assertEquals(2, parsed.importPackage().size());
        assertEquals("org.osgi.framework", parsed.importPackage().get(0).name());
        assertEquals("[1.10.0,2.0.0)",
                parsed.importPackage().get(0).attributes().get("version"));
        assertEquals("org.eclipse.core.resources",
                parsed.importPackage().get(1).name());
        assertEquals(1, parsed.exportPackage().size());
    }
}
