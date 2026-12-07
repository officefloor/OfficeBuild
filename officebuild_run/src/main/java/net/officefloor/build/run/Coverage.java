package net.officefloor.build.run;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.jacoco.agent.AgentJar;

/**
 * <p>
 * Measures what the tests run of the application, only when asked.
 * <p>
 * {@link #FOLDER} names the folder the measures are written to. The back end's
 * function then runs with JaCoCo's agent, writing {@link #BACK_END_FILE}, and
 * the template's Playwright fixture writes what each page ran of the front end.
 * Without it, nothing is measured.
 *
 * @author Daniel Sagenschneider
 */
public class Coverage {

	/**
	 * Environment variable naming the folder the measures are written to.
	 */
	public static final String FOLDER = "OFFICEBUILD_COVERAGE";

	/**
	 * File of what the back end ran, in JaCoCo's format.
	 */
	public static final String BACK_END_FILE = "backend.exec";

	/**
	 * JaCoCo's agent, as written in the folder.
	 */
	public static final String AGENT_FILE = "jacocoagent.jar";

	/**
	 * Obtains the folder the measures are written to.
	 *
	 * @return Folder, or <code>null</code> when not measuring.
	 */
	public static Path folder() {
		String folder = System.getenv(FOLDER);
		return ((folder == null) || folder.isBlank()) ? null : Path.of(folder).toAbsolutePath();
	}

	/**
	 * Obtains the arguments of the back end's JVM to measure what it runs.
	 *
	 * @param folder Folder the measures are written to, or <code>null</code>
	 *               when not measuring.
	 * @return Arguments, empty when not measuring.
	 * @throws IOException If fails to write the agent.
	 */
	public static List<String> javaArguments(Path folder) throws IOException {
		if (folder == null) {
			return List.of();
		}
		Files.createDirectories(folder);
		Path agent = folder.resolve(AGENT_FILE);
		if (!Files.isRegularFile(agent)) {
			AgentJar.extractTo(agent.toFile());
		}
		// Appended, as the function may be started more than once, and written as it ends
		return List.of("-javaagent:" + agent + "=destfile=" + folder.resolve(BACK_END_FILE)
				+ ",append=true,output=file,dumponexit=true");
	}

}
