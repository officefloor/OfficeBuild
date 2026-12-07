package net.officefloor.build.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.tools.ToolProvider;

import org.jacoco.agent.AgentJar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests working out which lines of a back end its tests ran, from what JaCoCo's
 * agent measured.
 *
 * @author Daniel Sagenschneider
 */
public class BackEndCoverageTest {

	private static final String PRICE = """
			package app;

			public class Price {

				// The price of a cake
				public static int of(String size) {
					if ("large".equals(size)) {
						return 30;
					}
					return 20;
				}

				public static void main(String[] arguments) {
					System.out.println(of("small"));
				}
			}
			""";

	@TempDir
	Path folder;

	@Test
	public void findsTheLinesRunAndNot() throws Exception {
		Path sources = this.folder.resolve("app/src/main/java");
		Path source = sources.resolve("app/Price.java");
		Files.createDirectories(source.getParent());
		Files.writeString(source, PRICE);
		Path classes = this.folder.resolve("app/target/classes");
		Files.createDirectories(classes);
		assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", classes.toString(),
				source.toString()));

		// Run with the agent, as the function runs
		Path agent = this.folder.resolve("jacocoagent.jar");
		AgentJar.extractTo(agent.toFile());
		Path measured = this.folder.resolve("backend.exec");
		Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-javaagent:" + agent + "=destfile=" + measured, "-cp", classes.toString(), "app.Price")
				.redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes());
		assertEquals(0, process.waitFor(), output);

		Map<String, Map<Integer, Boolean>> ran = BackEndCoverage.measure(this.folder, measured, classes,
				List.of(sources));
		assertEquals(Set.of("app/src/main/java/app/Price.java"), ran.keySet());
		Map<Integer, Boolean> lines = ran.get("app/src/main/java/app/Price.java");
		assertEquals(Boolean.TRUE, lines.get(7), "The test of the size");
		assertEquals(Boolean.FALSE, lines.get(8), "The large price, never asked");
		assertEquals(Boolean.TRUE, lines.get(10), "The small price");
		assertEquals(null, lines.get(5), "A comment holds no code");

		// Only the lines changed are counted
		assertEquals(new CoverageFigure(3, 2), CoverageFigure
				.of(ran, Map.of("app/src/main/java/app/Price.java", Set.of(5, 7, 8, 10), "web/src/api.ts", Set.of(1))));

		// Nothing run, so nothing covered
		Map<String, Map<Integer, Boolean>> none = BackEndCoverage.measure(this.folder, this.folder.resolve("none"),
				classes, List.of(sources));
		assertEquals(Boolean.FALSE, none.get("app/src/main/java/app/Price.java").get(10));
	}

	@Test
	public void nothingBuiltNothingFound() throws Exception {
		assertEquals(Map.of(), BackEndCoverage.measure(this.folder, this.folder.resolve("none"),
				this.folder.resolve("target/classes"), List.of()));
	}

}
