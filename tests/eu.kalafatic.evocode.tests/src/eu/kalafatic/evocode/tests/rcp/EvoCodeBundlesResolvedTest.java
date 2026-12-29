package eu.kalafatic.evocode.tests.rcp;

import org.junit.jupiter.api.Test;
import org.osgi.framework.Bundle;
import org.osgi.framework.FrameworkUtil;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** All EVO-Code bundles must be resolved (wired) in the OSGi runtime. */
class EvoCodeBundlesResolvedTest {

    @Test
    void allEvoCodeBundlesResolved() {
        Set<String> resolved = new HashSet<>();
        for (Bundle bundle : FrameworkUtil.getBundle(EvoCodeBundlesResolvedTest.class)
                .getBundleContext().getBundles()) {
            String name = bundle.getSymbolicName();
            if (name != null && name.startsWith("eu.kalafatic.evocode")) {
                resolved.add(name);
                assertTrue(bundle.getState() == Bundle.RESOLVED
                                || bundle.getState() == Bundle.ACTIVE
                                || bundle.getState() == Bundle.STARTING,
                        name + " must be resolved, state=" + bundle.getState());
            }
        }
        for (String expected : new String[]{
                "eu.kalafatic.evocode.core", "eu.kalafatic.evocode.config",
                "eu.kalafatic.evocode.repositories", "eu.kalafatic.evocode.harness",
                "eu.kalafatic.evocode.java.tooling", "eu.kalafatic.evocode.persistence",
                "eu.kalafatic.evocode.server", "eu.kalafatic.evocode.client",
                "eu.kalafatic.evocode.ui"}) {
            assertTrue(resolved.contains(expected), "bundle missing: " + expected);
        }
    }
}
