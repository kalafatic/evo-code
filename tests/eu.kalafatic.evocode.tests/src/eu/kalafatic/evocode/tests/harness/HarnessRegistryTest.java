package eu.kalafatic.evocode.tests.harness;

import eu.kalafatic.evocode.harness.registry.DefaultHarnessRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Harness registry contract: honest availability/integration reporting. The native
 * EVO-Code harness is always usable; external CLI harnesses report availability without
 * pretending backend integration.
 */
class HarnessRegistryTest {

    @Test
    void evoCodeHarnessIsIntegratedAndUsable() {
        var registry = new DefaultHarnessRegistry();
        var evoCode = registry.find("evo-code").orElseThrow();
        assertTrue(evoCode.integrated());
        assertTrue(evoCode.available());
        assertTrue(evoCode.usable());
        assertTrue(evoCode.capabilities().contains("tools"));
    }

    @Test
    void externalHarnessesAreHonestAboutIntegration() {
        var registry = new DefaultHarnessRegistry();
        assertEquals(4, registry.harnesses().size());
        for (var harness : registry.harnesses()) {
            if (harness.id().equals("evo-code")) {
                continue;
            }
            // external harnesses are never falsely advertised as executable
            assertFalse(harness.integrated());
            assertFalse(harness.usable());
            assertTrue(harness.description().contains("not integrated"));
        }
    }

    @Test
    void availabilityDetectionIsHonest() {
        var registry = new DefaultHarnessRegistry();
        // opencode may or may not be installed on this machine; either way the
        // descriptor must report consistent availability and never claim usability
        var opencode = registry.find("opencode").orElseThrow();
        assertFalse(opencode.integrated());
        assertEquals(opencode.integrated() && opencode.available(), opencode.usable());
        // usability is the only execution gate
        assertFalse(opencode.usable());
    }

    @Test
    void defaultSelectionDefaultsToEvoCodeAndCanChange() {
        var registry = new DefaultHarnessRegistry();
        assertEquals("evo-code", registry.defaultHarnessId().orElse(""));
        registry.selectDefaultHarness("opencode");
        assertEquals("opencode", registry.defaultHarnessId().orElse(""));
        registry.selectDefaultHarness("");
        assertTrue(registry.defaultHarnessId().isEmpty());
        registry.selectDefaultHarness("evo-code");
    }

    @Test
    void enablementCanBeToggledAndUnknownIdsAreRejected() {
        var registry = new DefaultHarnessRegistry();
        assertTrue(registry.isEnabled("evo-code"));
        registry.setHarnessEnabled("opencode", false);
        assertFalse(registry.isEnabled("opencode"));
        registry.setHarnessEnabled("opencode", true);
        assertTrue(registry.isEnabled("opencode"));
        assertTrue(registry.isEnabled("claude"));
        assertThrows(IllegalArgumentException.class,
                () -> registry.selectDefaultHarness("missing"));
        assertThrows(IllegalArgumentException.class,
                () -> registry.setHarnessEnabled("missing", true));
    }
}
