package net.officefloor.build.run;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import net.officefloor.cloud.awsemulator.lambda.FunctionInvoker;

/**
 * <p>
 * The application's function in a JVM of its own, as on Lambda, run by the
 * {@link FunctionRunner}.
 * <p>
 * It is given the environment Lambda gives it, reaches AWS Emulator through
 * <code>AWS_ENDPOINT_URL</code>, and trusts the emulator as well as every other
 * site. Each line it writes is given to be logged.
 *
 * @author Daniel Sagenschneider
 */
public class FunctionProcess implements FunctionInvoker, AutoCloseable {

	/**
	 * Longest to wait for the function to open.
	 */
	private static final Duration START_TIMEOUT = Duration.ofMinutes(3);

	/**
	 * Longest a request may take, as the function's timeout on Lambda.
	 */
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

	/**
	 * Environment variables never passed on, as they could reach real AWS.
	 */
	private static final List<String> REMOVED = List.of("AWS_PROFILE", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY",
			"AWS_SESSION_TOKEN", "AWS_SHARED_CREDENTIALS_FILE", "AWS_CONFIG_FILE", "AWS_WEB_IDENTITY_TOKEN_FILE",
			"AWS_ROLE_ARN", "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "AWS_CONTAINER_CREDENTIALS_FULL_URI",
			"AWS_CONTAINER_AUTHORIZATION_TOKEN", "AWS_CA_BUNDLE");

	/**
	 * Line the JVM writes about <code>JAVA_TOOL_OPTIONS</code>, which is not
	 * the application's.
	 */
	private static final String PICKED_UP = "Picked up JAVA_TOOL_OPTIONS";

	/**
	 * Writes the {@link FunctionRunner} where the function's JVM finds it, apart
	 * from everything else of OfficeBuild.
	 *
	 * @param folder Folder to write it in.
	 * @return The folder, for the class path.
	 * @throws IOException If fails to write.
	 */
	static Path writeRunner(Path folder) throws IOException {
		String resource = FunctionRunner.class.getName().replace('.', '/') + ".class";
		Path file = folder.resolve(resource);
		Files.createDirectories(file.getParent());
		try (InputStream input = FunctionRunner.class.getClassLoader().getResourceAsStream(resource)) {
			if (input == null) {
				throw new IOException("Can not find " + resource);
			}
			Files.write(file, input.readAllBytes());
		}
		return folder;
	}

	/**
	 * Finds a free port on loopback.
	 *
	 * @return Port.
	 * @throws IOException If none.
	 */
	static int freePort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		}
	}

	private final Process process;

	/**
	 * Input of the function, kept open while this JVM runs.
	 */
	private final java.io.OutputStream input;

	private final URI address;

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	private final Thread reader;

	/**
	 * Starts the function, waiting until it opens.
	 *
	 * @param handler     Handler, such as
	 *                    <code>package.Class::handleRequest</code>.
	 * @param classPath   Class path of the application.
	 * @param runner      Folder holding the {@link FunctionRunner}.
	 * @param environment Environment of the function.
	 * @param debugPort   Port a debugger attaches to, on loopback only, or 0 for
	 *                    none.
	 * @param lines       Receives each line the function writes.
	 * @throws Exception If fails to start, with why.
	 */
	public FunctionProcess(String handler, List<String> classPath, Path runner, Map<String, String> environment,
			int debugPort, Consumer<String> lines) throws Exception {
		int port = freePort();
		this.address = URI.create("http://127.0.0.1:" + port);
		List<String> entries = new ArrayList<>(classPath);
		entries.add(runner.toString());
		List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
		if (debugPort > 0) {
			command.add("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:" + debugPort);
		}
		command.addAll(Coverage.javaArguments(Coverage.folder()));
		command.addAll(List.of("-cp", String.join(java.io.File.pathSeparator, entries), FunctionRunner.class.getName(),
				String.valueOf(port), handler));
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
		REMOVED.forEach(builder.environment()::remove);
		builder.environment().putAll(environment);
		this.process = builder.start();
		// Kept open, so the function ends once this JVM ends, however it ends
		this.input = this.process.getOutputStream();
		this.reader = new Thread(() -> {
			try (BufferedReader reader = new BufferedReader(
					new InputStreamReader(this.process.getInputStream(), StandardCharsets.UTF_8))) {
				for (String line = reader.readLine(); line != null; line = reader.readLine()) {
					if (!line.startsWith(PICKED_UP)) {
						lines.accept(line);
					}
				}
			} catch (IOException ex) {
				// Stopped
			}
		}, "officebuild-function-output");
		this.reader.setDaemon(true);
		this.reader.start();
		try {
			this.awaitOpen();
		} catch (Exception ex) {
			this.close();
			throw ex;
		}
	}

	/**
	 * Waits until the function opens.
	 */
	private void awaitOpen() throws Exception {
		long end = System.currentTimeMillis() + START_TIMEOUT.toMillis();
		while (System.currentTimeMillis() < end) {
			if (!this.process.isAlive()) {
				this.reader.join(2000);
				throw new IllegalStateException("The application stopped as it started, with exit code "
						+ this.process.exitValue());
			}
			try {
				HttpResponse<Void> response = this.http.send(
						HttpRequest.newBuilder(this.address.resolve(FunctionRunner.READY_PATH))
								.timeout(Duration.ofSeconds(5)).GET().build(),
						HttpResponse.BodyHandlers.discarding());
				if (response.statusCode() == 200) {
					return;
				} else if (response.statusCode() == 500) {
					throw new IllegalStateException("The application failed to start: "
							+ response.headers().firstValue(FunctionRunner.FAILURE_HEADER).orElse("unknown"));
				}
			} catch (IOException ex) {
				// Not listening yet
			}
			Thread.sleep(200);
		}
		throw new IllegalStateException(
				"The application did not start within " + START_TIMEOUT.toSeconds() + " seconds");
	}

	/**
	 * Indicates whether the function is still running.
	 *
	 * @return <code>true</code> if running.
	 */
	public boolean isAlive() {
		return this.process.isAlive();
	}

	/*
	 * ================== FunctionInvoker =====================
	 */

	@Override
	public String invoke(String event) throws IOException, InterruptedException {
		HttpResponse<String> response = this.http.send(
				HttpRequest.newBuilder(this.address.resolve(FunctionRunner.INVOKE_PATH)).timeout(REQUEST_TIMEOUT)
						.POST(HttpRequest.BodyPublishers.ofString(event, StandardCharsets.UTF_8)).build(),
				HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		if (response.statusCode() != 200) {
			throw new IOException("The application failed to handle the request");
		}
		return response.body();
	}

	@Override
	public void close() throws Exception {
		try {
			this.input.close();
		} catch (IOException ex) {
			// Already ended
		}
		this.process.destroy();
		if (!this.process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
			this.process.destroyForcibly();
		}
		this.reader.join(2000);
	}

}
