package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.tools.ToolProvider;

import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.build.quality.WebQuality;

/**
 * Tests the <code>coverage</code> goal. What each side's measure finds is
 * tested in <code>officebuild_quality</code>.
 *
 * @author Daniel Sagenschneider
 */
public class CoverageMojoTest {

	@TempDir
	Path folder;

	private String since;

	private final List<String> infos = new ArrayList<>();

	@BeforeEach
	public void project() throws Exception {
		this.write("app/src/main/java/app/Greeting.java", "package app;\n\npublic class Greeting {\n}\n");
		this.write("web/package.json", "{ \"name\": \"web\" }\n");
		this.git("init", "--quiet", "--initial-branch=main");
		this.git("add", "--all");
		this.git("-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "--quiet", "--message", "Set up");
		this.since = this.git("rev-parse", "HEAD").strip();
	}

	@Test
	public void measuresTheChangedLines() throws Exception {
		// A change to the back end, never run, and to the front end, partly run
		Path source = this.write("app/src/main/java/app/Price.java",
				"package app;\n\npublic class Price {\n\n\tpublic static int of() {\n\t\treturn 20;\n\t}\n}\n");
		Path classes = this.folder.resolve("app/target/classes");
		Files.createDirectories(classes);
		assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", classes.toString(),
				source.toString()));
		this.write("web/src/api.ts", "one\ntwo\nthree\n");

		this.mojo(this.since).execute();
		assertEquals("OFFICEBUILD_COVERAGE {\"status\":\"measured\",\"backEnd\":{\"lines\":2,\"covered\":0},"
				+ "\"frontEnd\":{\"lines\":2,\"covered\":1}}", this.answer());
	}

	@Test
	public void saysWhenItCanNotMeasure() throws Exception {
		this.mojo("no-such-commit").execute();
		String answer = this.answer();
		assertTrue(answer.startsWith("OFFICEBUILD_COVERAGE {\"status\":\"not_measured\",\"message\":"), answer);
	}

	private CoverageMojo mojo(String since) {
		CoverageMojo mojo = new CoverageMojo();
		mojo.since = since;
		mojo.root = this.folder.toFile();
		mojo.projects = List.of(this.project("app"), this.project("web"));
		mojo.webQuality = new WebQuality((directory, command, output) -> {
			output.accept("OFFICEBUILD_LINES src/api.ts\t1\t3");
			return 0;
		}, this.folder);
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				CoverageMojoTest.this.infos.add(content.toString());
			}
		});
		return mojo;
	}

	private MavenProject project(String module) {
		Path base = this.folder.resolve(module);
		MavenProject project = new MavenProject();
		project.setFile(base.resolve("pom.xml").toFile());
		project.getBuild().setDirectory(base.resolve("target").toString());
		project.getBuild().setOutputDirectory(base.resolve("target/classes").toString());
		project.addCompileSourceRoot(base.resolve("src/main/java").toString());
		return project;
	}

	private String answer() {
		return this.infos.stream().filter((line) -> line.startsWith(CoverageMojo.ANSWER_LINE)).findFirst()
				.orElseThrow();
	}

	private Path write(String file, String content) throws Exception {
		Path path = this.folder.resolve(file);
		Files.createDirectories(path.getParent());
		Files.writeString(path, content);
		return path;
	}

	private String git(String... arguments) throws Exception {
		List<String> command = new ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		Process process = new ProcessBuilder(command).directory(this.folder.toFile()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes());
		assertEquals(0, process.waitFor(), output);
		return output;
	}

}
