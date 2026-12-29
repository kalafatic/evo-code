package eu.kalafatic.evocode.tests.javatoo;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.kalafatic.evocode.java.tooling.pde.PluginXmlInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

/** PDE plugin.xml inspection: extension point and instance identity. */
class PluginXmlInfoTest {

    @TempDir
    Path temp;

    @Test
    void extensionInstancesExposeIdsNamesAndClasses() throws Exception {
        Path pluginXml = temp.resolve("plugin.xml");
        Files.writeString(pluginXml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <plugin>
                  <extension-point id="example.point" name="Example Point" schema="schema/x.exsd"/>
                  <extension point="org.eclipse.ui.views">
                    <view id="example.view" name="Example View" class="example.View"/>
                  </extension>
                </plugin>
                """);
        PluginXmlInfo info = new PluginXmlInfo(pluginXml);
        assertEquals(1, info.extensionPoints().size());
        assertEquals("example.point", info.extensionPoints().get(0).id());
        assertEquals(1, info.extensions().size());
        assertEquals(1, info.extensions().get(0).instances().size());
        var instance = info.extensions().get(0).instances().get(0);
        assertEquals("view", instance.element());
        assertEquals("example.view", instance.id());
        assertEquals("Example View", instance.name());
        assertEquals("example.View", instance.className());
    }
}
