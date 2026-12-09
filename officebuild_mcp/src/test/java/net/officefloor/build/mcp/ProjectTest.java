package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests finding the module of a {@link Project} that deploys.
 *
 * @author Daniel Sagenschneider
 */
public class ProjectTest {

	static final String PLUGIN = "<plugin><groupId>net.officefloor.cloud</groupId>"
			+ "<artifactId>officebuild-maven-plugin</artifactId>";

	static void pom(Path file, String content) throws Exception {
		Files.createDirectories(file.getParent());
		Files.writeString(file, "<project>" + content + "</project>");
	}

	/**
	 * Writes a project of a back end and front end, as the check application.
	 */
	static void backAndFront(Path folder) throws Exception {
		pom(folder.resolve("pom.xml"), "<modules><module>app</module></modules><pluginManagement><plugins>" + PLUGIN
				+ "</plugin></plugins></pluginManagement>");
		pom(folder.resolve("app/pom.xml"), "<build><plugins>" + PLUGIN
				+ "<configuration><application>shop</application><region>ap-southeast-2</region></configuration>"
				+ "</plugin></plugins></build>");
		pom(folder.resolve("web/node_modules/other/pom.xml"), PLUGIN + "<application>not-this</application>");
	}

	@Test
	public void findsBackEndOfSeveralModules(@TempDir Path folder) throws Exception {
		backAndFront(folder);
		Project project = Project.find(folder);
		assertEquals("app", project.getModule());
		assertEquals("shop", project.getApplication());
		assertEquals("ap-southeast-2", project.getRegion());
		assertEquals(folder.resolve("app/target/officebuild/production/deployed.json"),
				project.getDeployedFile("production"));
	}

	@Test
	public void setsTheRegion(@TempDir Path folder) throws Exception {
		backAndFront(folder);
		assertEquals("eu-west-2", Project.find(folder).setRegion("eu-west-2").getRegion());
		assertEquals("eu-west-2", Project.find(folder).getRegion(), "Written");
		assertTrue(Files.readString(folder.resolve("app/pom.xml")).contains("<region>eu-west-2</region>"));
		assertThrows(IllegalArgumentException.class, () -> Project.find(folder).setRegion("</region>"));

		// Added when not there
		pom(folder.resolve("pom.xml"), PLUGIN + "<configuration><application>solo</application></configuration>");
		assertEquals("us-gov-west-1", Project.find(folder).setRegion("us-gov-west-1").getRegion());
		assertEquals("us-gov-west-1", Project.find(folder).getRegion());
	}

	@Test
	public void projectOfOneModule(@TempDir Path folder) throws Exception {
		pom(folder.resolve("pom.xml"), PLUGIN + "<configuration><application>solo</application></configuration>");
		Project project = Project.find(folder);
		assertEquals(".", project.getModule());
		assertEquals("solo", project.getApplication());
		assertEquals(null, project.getRegion());
	}

	@Test
	public void saysWhatIsMissing(@TempDir Path folder) throws Exception {
		IllegalStateException noProject = assertThrows(IllegalStateException.class, () -> Project.find(folder));
		assertTrue(noProject.getMessage().contains("No Maven project"), noProject.getMessage());

		pom(folder.resolve("pom.xml"), "<artifactId>plain</artifactId>");
		IllegalStateException noApplication = assertThrows(IllegalStateException.class, () -> Project.find(folder));
		assertTrue(noApplication.getMessage().contains("nothing says what to deploy"), noApplication.getMessage());
	}

}
