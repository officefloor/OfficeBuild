package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.ComponentDefinition;
import net.officefloor.cloud.cloudformation.FrontDoor;
import net.officefloor.cloud.cloudformation.WebAcl;

/**
 * Tests the key command.
 *
 * @author Daniel Sagenschneider
 */
public class AssembleMojoTest {

	/**
	 * Writes a component's built definition into its folder.
	 */
	private static void component(Path folder, String name, int rules) throws Exception {
		component(folder, name, rules, null);
	}

	/**
	 * Writes a component's built definition, choosing the CloudFront plan.
	 */
	private static void component(Path folder, String name, int rules, FrontDoor.Plan plan) throws Exception {
		CloudFormationTemplate template = new CloudFormationTemplate();
		if (plan != null) {
			FrontDoor.of(template).plan(plan);
		}
		template.addResource(CloudFormationTemplate.logicalId("Table", name), "AWS::DynamoDB::Table", Map.of("TableName", name));
		FrontDoor.of(template).addApi(CloudFormationTemplate.logicalId("Api", name), Map.of("DomainName", name + ".example.com"),
				List.of("/" + name + "/*"));
		for (int i = 0; i < rules; i++) {
			WebAcl.of(template).rateLimit(name + i, 10, "POST", List.of("/" + name + "/" + i));
		}
		Path file = folder.resolve(name).resolve(ComponentDefinition.FOLDER_LOCATIONS.get(0));
		Files.createDirectories(file.getParent());
		Files.writeString(file, ComponentDefinition.write(template, name));
	}

	private static AssembleMojo mojo(Path base, String... components) {
		AssembleMojo mojo = new AssembleMojo();
		mojo.baseDirectory = base.toFile();
		mojo.environment = "production";
		mojo.components = java.util.Arrays.stream(components).map(File::new).toList();
		return mojo;
	}

	@Test
	public void writesDeployment(@TempDir Path base) throws Exception {
		component(base, "app", 2);
		component(base, "search", 1);
		mojo(base, "app", "search").execute();
		Path output = base.resolve("target/officebuild/production");
		for (String file : new String[] { "EdgeFirst.json", "Main.json", "EdgeLast.json",
				ApplicationAssembly.MANIFEST_FILE }) {
			assertTrue(Files.isRegularFile(output.resolve(file)), file);
		}
		String manifest = Files.readString(output.resolve(ApplicationAssembly.MANIFEST_FILE));
		assertTrue(manifest.contains("\"Components\":[\"app\",\"search\"]"), manifest);
	}

	@Test
	public void failsNamingComponents(@TempDir Path base) throws Exception {
		// Pay as you go, as on the Free plan one rule limits each address for all
		component(base, "app", 51, FrontDoor.Plan.NONE);
		component(base, "search", 50, FrontDoor.Plan.NONE);
		MojoFailureException failure = assertThrows(MojoFailureException.class,
				() -> mojo(base, "app", "search").execute());
		assertTrue(failure.getMessage().contains("allows 100 WAF rules"), failure.getMessage());
		assertTrue(failure.getMessage().contains("from app") && failure.getMessage().contains("from search"),
				failure.getMessage());
	}

	@Test
	public void failsWhenNotBuilt(@TempDir Path base) {
		MojoFailureException failure = assertThrows(MojoFailureException.class, () -> mojo(base, "missing").execute());
		assertTrue(failure.getMessage().contains("Build the component first"), failure.getMessage());
	}

}
