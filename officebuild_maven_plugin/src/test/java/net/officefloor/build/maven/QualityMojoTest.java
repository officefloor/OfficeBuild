package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.build.quality.WebQuality;

/**
 * Tests the <code>quality</code> goal. What each checker finds is tested in
 * <code>officebuild_quality</code>.
 *
 * @author Daniel Sagenschneider
 */
public class QualityMojoTest {

	/**
	 * The front end's checker, installed by pnpm, as <code>test-local.sh</code>
	 * does.
	 */
	private static final Path CHECKER = Path.of("..", "officebuild_quality", "web").toAbsolutePath().normalize();

	@TempDir
	Path folder;

	private final List<String> errors = new ArrayList<>();

	private final List<String> infos = new ArrayList<>();

	@Test
	public void passesCleanCode() throws Exception {
		this.write("app/src/main/java/app/Greeting.java", "package app;\n\npublic class Greeting {\n}\n");
		this.mojo("app").execute();
		assertEquals(List.of(), this.errors);
		assertTrue(this.infos.contains("The quality of the code passed"), this.infos.toString());
	}

	@Test
	public void failsWithEachProblemOfTheBackEnd() throws Exception {
		this.write("app/src/main/java/app/Orders.java",
				"package app;\n\npublic class Orders {\n\n\tprivate int unused;\n}\n");
		// Generated code is not the application's own
		this.write("app/target/generated-sources/app/Made.java",
				"package app;\n\npublic class Made {\n\n\tprivate int unused;\n}\n");
		MojoFailureException failure = assertThrows(MojoFailureException.class, () -> this.mojo("app").execute());
		assertEquals("The quality of the code did not pass, with 1 problems to fix", failure.getMessage());
		assertEquals(1, this.errors.size());
		assertTrue(this.errors.get(0).startsWith("app/src/main/java/app/Orders.java:5 UnusedPrivateField: "),
				this.errors.get(0));
	}

	@Test
	public void formatsThenChecksTheFrontEnd() throws Exception {
		this.write("web/package.json", "{ \"name\": \"web\", \"private\": true }\n");
		this.write("web/src/api.ts", "export const greeting = \"Hello\"\n");
		this.mojo("web").execute();
		assertEquals("export const greeting = 'Hello';\n", Files.readString(this.folder.resolve("web/src/api.ts")));
		assertTrue(this.infos.contains("Formatted web/src/api.ts"), this.infos.toString());

		this.write("web/src/debug.ts", "export function debug(a: unknown) {\n  console.log(a);\n}\n");
		assertThrows(MojoFailureException.class, () -> this.mojo("web").execute());
		assertEquals(List.of("web/src/debug.ts:2 no-console: Unexpected console statement."), this.errors);
	}

	@Test
	public void checksTheMigrationsHoldOnlyWhatDsqlAccepts() throws Exception {
		this.write("app/src/main/resources/db/migration/V1__item.sql",
				"CREATE TABLE item (id UUID PRIMARY KEY, name VARCHAR(100));\n");
		this.mojo("app").execute();
		assertTrue(this.infos.contains("Checking the database's migrations hold only what Aurora DSQL accepts"),
				this.infos.toString());

		this.write("app/src/main/resources/db/migration/V2__item_colour.sql",
				"ALTER TABLE item ADD COLUMN colour VARCHAR(20) DEFAULT 'red';\n");
		assertThrows(MojoFailureException.class, () -> this.mojo("app").execute());
		assertEquals(1, this.errors.size());
		assertTrue(this.errors.get(0).startsWith(
				"app/src/main/resources/db/migration/V2__item_colour.sql:1 dsql-lint/add_column_constraint: "),
				this.errors.get(0));
	}

	private QualityMojo mojo(String module) throws Exception {
		Path base = this.folder.resolve(module);
		Files.createDirectories(base);
		MavenProject project = new MavenProject();
		project.setFile(base.resolve("pom.xml").toFile());
		project.getBuild().setDirectory(base.resolve("target").toString());
		project.getBuild().setOutputDirectory(base.resolve("target/classes").toString());
		project.addCompileSourceRoot(base.resolve("src/main/java").toString());
		project.addCompileSourceRoot(base.resolve("target/generated-sources").toString());
		QualityMojo mojo = new QualityMojo();
		mojo.project = project;
		mojo.root = this.folder.toFile();
		mojo.javaVersion = "17";
		mojo.webQuality = new WebQuality(WebQuality.PROCESSES, CHECKER);
		this.errors.clear();
		this.infos.clear();
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void error(CharSequence content) {
				QualityMojoTest.this.errors.add(content.toString());
			}

			@Override
			public void info(CharSequence content) {
				QualityMojoTest.this.infos.add(content.toString());
			}
		});
		return mojo;
	}

	private void write(String file, String content) throws Exception {
		Path path = this.folder.resolve(file);
		Files.createDirectories(path.getParent());
		Files.writeString(path, content);
	}

}
