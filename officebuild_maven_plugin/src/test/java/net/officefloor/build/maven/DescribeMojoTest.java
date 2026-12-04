package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.cloudformation.ComponentDefinition;

/**
 * Tests the <code>describe</code> goal running OfficeCloud's describing. What is
 * described is tested in OfficeCloud.
 *
 * @author Daniel Sagenschneider
 */
public class DescribeMojoTest {

	private static DescribeMojo mojo(Path output, Map<String, String> properties) {
		DescribeMojo mojo = new DescribeMojo();
		mojo.artifactId = "Orders_Service";
		mojo.outputDirectory = output.toFile();
		String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		mojo.classpathElements = Arrays.asList(classPath.split(File.pathSeparator));
		mojo.properties = properties;
		return mojo;
	}

	@Test
	public void writesDefinitionIntoBuiltClasses(@TempDir Path output) throws Exception {
		mojo(output, null).execute();
		Path file = output.resolve(ComponentDefinition.JAR_ENTRY);
		assertTrue(Files.isRegularFile(file), "Carried in the jar");
		String json = Files.readString(file);
		assertTrue(json.contains("\"Component\":\"orders-service\""), json);
	}

	@Test
	public void namedComponent(@TempDir Path output) throws Exception {
		DescribeMojo mojo = mojo(output, null);
		mojo.component = "orders";
		mojo.execute();
		String json = Files.readString(output.resolve(ComponentDefinition.JAR_ENTRY));
		assertTrue(json.contains("\"Component\":\"orders\""), json);
	}

	@Test
	public void failureReported(@TempDir Path output) {
		DescribeMojo mojo = mojo(output, null);
		mojo.classpathElements = List.of(output.toString()); // no OfficeFloor
		MojoFailureException failure = assertThrows(MojoFailureException.class, () -> mojo.execute());
		assertTrue(failure.getMessage().contains("Failed to describe orders-service"), failure.getMessage());
		assertTrue(failure.getMessage().contains("Does it depend on OfficeFloor"), failure.getMessage());
	}

}
