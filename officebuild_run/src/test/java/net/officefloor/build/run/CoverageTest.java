package net.officefloor.build.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests measuring what the back end runs.
 *
 * @author Daniel Sagenschneider
 */
public class CoverageTest {

	@TempDir
	Path folder;

	/**
	 * Run in a JVM of its own, as the function is.
	 */
	public static class Ran {

		public static void main(String[] arguments) {
			System.out.println("ran");
		}
	}

	@Test
	public void nothingMeasuredUnlessAsked() throws Exception {
		assertEquals(List.of(), Coverage.javaArguments(null));
	}

	@Test
	public void measuresWhatTheJvmRuns() throws Exception {
		Path measures = this.folder.resolve("coverage");
		List<String> arguments = Coverage.javaArguments(measures);
		assertEquals(1, arguments.size());
		assertTrue(Files.isRegularFile(measures.resolve(Coverage.AGENT_FILE)), "Agent written");

		// Run twice, as the function may be started again, each measure kept
		long size = 0;
		for (int run = 0; run < 2; run++) {
			List<String> command = new ArrayList<>(
					List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
			command.addAll(arguments);
			command.addAll(List.of("-cp", System.getProperty("java.class.path"), Ran.class.getName()));
			Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
			String output = new String(process.getInputStream().readAllBytes());
			assertEquals(0, process.waitFor(), output);
			Path measured = measures.resolve(Coverage.BACK_END_FILE);
			assertTrue(Files.size(measured) > size, "Appended");
			size = Files.size(measured);
		}
	}

}
