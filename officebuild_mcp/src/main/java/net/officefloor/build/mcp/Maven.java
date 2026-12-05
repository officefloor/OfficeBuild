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
	 * Maven left running, such as running the application.
	 */
	interface Started {

		/**
		 * Indicates whether still running.
		 *
		 * @return <code>true</code> if running.
		 */
		boolean isAlive();

		/**
		 * Stops it, and all it started, waiting until stopped.
		 *
		 * @throws InterruptedException If interrupted waiting.
		 */
		void stop() throws InterruptedException;
	}

	/**
	 * Starts Maven, leaving it running, such as to run the application until
	 * stopped.
	 *
	 * @param folder      Folder to run in.
	 * @param arguments   Arguments, such as the goal.
	 * @param environment Further environment variables. Never written out.
	 * @param output      Receives each line Maven writes, from another thread.
	 * @return {@link Started}.
	 * @throws IOException If fails to start Maven.
	 */
	default Started start(Path folder, List<String> arguments, Map<String, String> environment,
			Consumer<String> output) throws IOException {
		throw new UnsupportedOperationException("This Maven can not be left running");
	}

	/**
	 * Maven as installed: the project's wrapper, <code>mvnw</code>, when it has
	 * one, otherwise <code>mvn</code>.
	 *
	 * @return {@link Maven}.
	 */
	static Maven installed() {
		return new Maven() {

			private Process process(Path folder, List<String> arguments, Map<String, String> environment)
					throws IOException {
				List<String> command = new ArrayList<>();
				Path wrapper = folder.resolve("mvnw");
				command.add(Files.isExecutable(wrapper) ? wrapper.toString() : "mvn");
				command.addAll(arguments);
				ProcessBuilder builder = new ProcessBuilder(command).directory(folder.toFile())
						.redirectErrorStream(true);
				builder.environment().putAll(environment);
				Process process = builder.start();
				process.getOutputStream().close(); // never waits on a person
				return process;
			}

			private void read(Process process, Consumer<String> output) throws IOException {
				try (BufferedReader reader = new BufferedReader(
						new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
					for (String line = reader.readLine(); line != null; line = reader.readLine()) {
						output.accept(line);
					}
				}
			}

			@Override
			public int run(Path folder, List<String> arguments, Map<String, String> environment,
					Consumer<String> output) throws IOException, InterruptedException {
				Process process = this.process(folder, arguments, environment);
				this.read(process, output);
				return process.waitFor();
			}

			@Override
			public Started start(Path folder, List<String> arguments, Map<String, String> environment,
					Consumer<String> output) throws IOException {
				Process process = this.process(folder, arguments, environment);
				Thread reader = new Thread(() -> {
					try {
						this.read(process, output);
					} catch (IOException ex) {
						// Stopped
					}
				}, "officebuild-maven-output");
				reader.setDaemon(true);
				reader.start();
				return new Started() {

					@Override
					public boolean isAlive() {
						return process.isAlive();
					}

					@Override
					public void stop() throws InterruptedException {

						// Maven first, so it stops what it started, then anything left
						List<ProcessHandle> started = process.descendants().toList();
						process.destroy();
						if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
							process.destroyForcibly();
						}
						for (ProcessHandle left : started) {
							left.destroyForcibly();
						}

						// Ended, so what they held, such as a port, is free to run again
						for (ProcessHandle left : started) {
							try {
								left.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
							} catch (java.util.concurrent.ExecutionException
									| java.util.concurrent.TimeoutException ex) {
								// Ended as far as can be waited for
							}
						}
						reader.join(5000);
					}
				};
			}
		};
	}

}
