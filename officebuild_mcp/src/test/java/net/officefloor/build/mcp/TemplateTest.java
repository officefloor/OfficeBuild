package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Tests {@link Template}.
 *
 * @author Daniel Sagenschneider
 */
public class TemplateTest {

	@Test
	public void fixedWhenBuilt() {
		Template template = Template.of();
		assertEquals("net.officefloor.build", template.groupId());
		assertEquals("template", template.artifactId());
		assertTrue(template.version().matches("[0-9]+\\.[0-9]+\\.[0-9]+(-SNAPSHOT)?"), "The platform's version: " + template.version());
		assertEquals("net.officefloor.build:template:" + template.version() + ":zip", template.artifact());
		assertTrue(template.vitePluginVersion().matches("[0-9]+\\.[0-9]+\\.[0-9]+(-SNAPSHOT)?"),
				"Released with OfficeCloud: " + template.vitePluginVersion());
		assertTrue(template.playwrightVersion().matches("[0-9]+\\.[0-9]+\\.[0-9]+"),
				"Playwright's released version: " + template.playwrightVersion());
		assertTrue(template.platformVersion().matches("[0-9]+\\.[0-9]+\\.[0-9]+(-SNAPSHOT)?"),
				"This OfficeBuild's version: " + template.platformVersion());
	}

	@Test
	public void unpackedWithOneCommand() {
		Template template = new Template("net.officefloor.build", "template", "1.2.3", "3.8.1", "1.0.0", "1.65.2", "1.2.3");
		assertEquals(List.of("-B", "org.apache.maven.plugins:maven-dependency-plugin:3.8.1:unpack",
				"-Dartifact=net.officefloor.build:template:1.2.3:zip", "-DoutputDirectory=/work/shop"),
				template.unpackArguments(Path.of("/work/shop")));
	}

}
