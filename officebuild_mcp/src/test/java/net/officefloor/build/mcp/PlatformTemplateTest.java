package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <p>
 * Verifies the template the platform names, before the platform is released.
 * <p>
 * Seeds an application from the real template, as OfficeAssistant does, and
 * checks the template names the platform's version of the front end's Vite
 * plugin in both its <code>package.json</code> and its lock file. A front end
 * is built with its lock file frozen, so a template naming another version
 * would never build. Its black box tests must name the platform's Playwright,
 * as OfficeAssistant's image has only that version's browser.
 * <p>
 * The template moves forward on its own, with Dependabot. So a difference means
 * one of them moved forward, and both are to move to the later version. Found
 * here, in the pipeline, it never reaches people. As the platform is released,
 * this checks the template release it is locked to.
 * <p>
 * The template comes from the local Maven repository, put there by
 * <code>mvn -f release/pom.xml install</code> in OfficeTemplate, or from Maven
 * Central once released.
 *
 * @author Daniel Sagenschneider
 */
public class PlatformTemplateTest {

	/**
	 * Said of a difference, as one of them moved forward.
	 */
	private static final String LATER = "One of the platform and the template moved forward, so move both to the later"
			+ " version: the platform in platform/pom.xml, or the template in OfficeTemplate";

	@Test
	public void templateMatchesPlatform(@TempDir Path work) throws Exception {
		Template template = Template.of();
		StringBuilder output = new StringBuilder();
		Seeding.Status status = new Seeding(template, Maven.installed()).seed(work, "verify-template",
				(line) -> output.append(line).append('\n'));
		assertEquals(Seeding.Status.SEEDED, status, "Seeding " + template.artifact()
				+ ". Install it with mvn -f release/pom.xml install in OfficeTemplate.\n" + output);

		// Seeded as this platform's application
		Path application = work.resolve("verify-template");
		assertTrue(Files.readString(application.resolve("pom.xml"))
				.contains("<officebuild-version>" + template.platformVersion() + "</officebuild-version>"));
		assertEquals("verify-template", Project.find(application).getApplication());

		// The lock file holds the platform's Vite plugin, as package.json does
		String lock = Files.readString(application.resolve("web/pnpm-lock.yaml"));
		Matcher importer = Pattern
				.compile("'@officefloor/officecloud-vite':\\s*\\n\\s*specifier: (\\S+)\\s*\\n\\s*version: ([^(\\s]+)")
				.matcher(lock);
		assertTrue(importer.find(), "The template's lock file names @officefloor/officecloud-vite");
		assertEquals(template.vitePluginVersion(), importer.group(1),
				"The template's lock file must name the platform's Vite plugin. " + LATER);
		assertEquals(template.vitePluginVersion(), importer.group(2),
				"The template's lock file must lock the platform's Vite plugin. " + LATER);

		// The tests name the platform's Playwright, whose browser the image has
		assertTrue(Files.readString(application.resolve("tests/package.json"))
				.contains("\"@playwright/test\": \"" + template.playwrightVersion() + "\""),
				"The template's tests must name Playwright " + template.playwrightVersion()
						+ ", the browser OfficeAssistant's image has. " + LATER);
		Matcher playwright = Pattern
				.compile("'@playwright/test':\\s*\\n\\s*specifier: (\\S+)\\s*\\n\\s*version: ([^(\\s]+)")
				.matcher(Files.readString(application.resolve("tests/pnpm-lock.yaml")));
		assertTrue(playwright.find(), "The template's tests' lock file names @playwright/test");
		assertEquals(template.playwrightVersion(), playwright.group(2),
				"The template's tests must lock Playwright " + template.playwrightVersion()
						+ ". " + LATER);
	}

}
