package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <p>
 * Lists, describes and adds components in an application seeded from the real
 * template, with Maven, as the AI does through the MCP server.
 * <p>
 * The components come from the local Maven repository, put there by
 * <code>mvn install</code> of OfficeCloud, and this plugin by
 * <code>mvn install</code> here, or from Maven Central once released.
 *
 * @author Daniel Sagenschneider
 */
public class CatalogueTemplateTest {

	@Test
	@SuppressWarnings("unchecked")
	public void listDescribeAndAdd(@TempDir Path work) throws Exception {
		Template template = Template.of();
		StringBuilder output = new StringBuilder();
		Seeding.Status status = new Seeding(template, Maven.installed()).seed(work, "catalogue",
				(line) -> output.append(line).append('\n'));
		assertEquals(Seeding.Status.SEEDED, status, output.toString());
		Path application = work.resolve("catalogue");
		PasswordPage passwords = new PasswordPage();
		try {
			OfficeBuildTools tools = new OfficeBuildTools(application, Maven.installed(), passwords);

			// Hosting is used from the template, the others are not
			OfficeBuildTools.Outcome listed = tools.listComponents();
			assertTrue(listed.isSuccess(), listed.getMessage());
			Map<String, Map<String, Object>> components = byName(
					(List<Map<String, Object>>) listed.getDetails().get("components"));
			assertEquals("direct", components.get("hosting").get("used"));
			assertEquals(true, components.get("hosting").get("fromPlatform"));
			for (String name : List.of("cognito", "key-value-store", "database", "email", "storage", "password",
					"google", "facebook", "apple", "amazon", "linkedin")) {
				assertEquals("no", components.get(name).get("used"), name);
			}
			assertTrue(((List<Object>) components.get("cognito").get("services")).contains("Amazon Cognito"));

			// Guide in full
			OfficeBuildTools.Outcome hosting = tools.describeComponent("hosting");
			assertTrue(hosting.isSuccess(), hosting.getMessage());
			assertTrue(hosting.getMessage().startsWith("# Hosting"), hosting.getMessage());
			assertTrue(hosting.getMessage().contains("public class Application"), "Snippets put in");
			assertTrue(hosting.getMessage().endsWith("never add it again."), hosting.getMessage());

			// Sign in added, bringing the key value store for its sessions
			OfficeBuildTools.Outcome added = tools.addComponent("cognito");
			assertTrue(added.isSuccess(), added.getMessage());
			assertEquals("added", added.getDetails().get("status"));
			assertTrue(Files.readString(application.resolve("app/pom.xml"))
					.contains("<artifactId>officecloud_cognito</artifactId>"));
			assertEquals("already_added", tools.addComponent("cognito").getDetails().get("status"));
			components = byName((List<Map<String, Object>>) tools.listComponents().getDetails().get("components"));
			assertEquals("direct", components.get("cognito").get("used"));
			assertEquals("through", components.get("key-value-store").get("used"));
			assertEquals("cognito", components.get("key-value-store").get("through"));

			// A way of signing in, from OfficeAuthentication, keeps the base it plugs into
			assertEquals(true, components.get("password").get("fromPlatform"));
			OfficeBuildTools.Outcome password = tools.addComponent("password");
			assertTrue(password.isSuccess(), password.getMessage());
			assertTrue(Files.readString(application.resolve("app/pom.xml"))
					.contains("<artifactId>officeauthentication_password</artifactId>"));
			components = byName((List<Map<String, Object>>) tools.listComponents().getDetails().get("components"));
			assertEquals("direct", components.get("password").get("used"));
			assertEquals("direct", components.get("cognito").get("used"));

			// Unknown
			OfficeBuildTools.Outcome unknown = tools.addComponent("payments");
			assertEquals("not_found", unknown.getDetails().get("status"));
		} finally {
			passwords.close();
		}
	}

	private static Map<String, Map<String, Object>> byName(List<Map<String, Object>> components) {
		Map<String, Map<String, Object>> byName = new java.util.LinkedHashMap<>();
		for (Map<String, Object> component : components) {
			byName.put(String.valueOf(component.get("name")), component);
		}
		return byName;
	}

}
