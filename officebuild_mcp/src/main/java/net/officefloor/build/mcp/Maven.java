package net.officefloor.build.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * <p>
 * Runs Maven in the project, as a person would, so the OfficeBuild goals run
 * with the project's own class path and configuration.
 * <p>
 * Answers such as passwords are given to Maven as environment variables, never
 * as arguments, so they are not seen in the list of running processes nor
 * written in any output.
 *
 * @author Daniel Sagenschneider
 */
public interface Maven {

	/**
	 * Runs Maven.
	 *
	 * @param folder      Folder to run in.
	 * @param arguments   Arguments, such as the goal.
	 * @param environment Further environment variables. Never written out.
	 * @param output      Receives each line Maven writes.
	 * @return Exit code, 0 when it worked.
	 * @throws IOException          If fails to run Maven.
	 * @throws InterruptedException If interrupted waiting.
	 */
	int run(Path folder, List<String> arguments, Map<String, String> environment, Consumer<String> output)
			throws IOException, InterruptedException;

	/**
	 * Maven as installed: the project's wrapper, <code>mvnw</code>, when it has
	 * one, otherwise <code>mvn</code>.
	 *
	 * @return {@link Maven}.
	 */
	static Maven installed() {
		return (folder, arguments, environment, output) -> {
			List<String> command = new ArrayList<>();
			Path wrapper = folder.resolve("mvnw");
			command.add(Files.isExecutable(wrapper) ? wrapper.toString() : "mvn");
			command.addAll(arguments);
			ProcessBuilder builder = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true);
			builder.environment().putAll(environment);
			Process process = builder.start();
			process.getOutputStream().close(); // never waits on a person
			try (BufferedReader reader = new BufferedReader(
					new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
				for (String line = reader.readLine(); line != null; line = reader.readLine()) {
					output.accept(line);
				}
			}
			return process.waitFor();
		};
	}

}
