package net.officefloor.build.run;

import java.net.URI;
import java.nio.file.Path;
import java.util.function.Consumer;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import net.officefloor.cloud.awsemulator.AwsEmulator;
import net.officefloor.cloud.awsemulator.lambda.LocalFunctionUrl;

/**
 * <p>
 * Runs the application locally for its black box tests, as
 * <code>officebuild:run</code> runs it to try it, on AWS Emulator kept running
 * on its own port, {@link LocalRun#TEST_EMULATOR_PORT}, so testing never changes
 * what is being tried.
 * <p>
 * Register it on a static field:
 *
 * <pre>
 * &#64;RegisterExtension
 * static final LocalRunExtension application = new LocalRunExtension().seed(Path.of("../tests/data"));
 * </pre>
 *
 * It runs what the build last described, so the project is built first, such
 * as by <code>mvn install</code> or the IDE's build of it. A failure to start
 * names its {@link LocalRun.Status}.
 *
 * @author Daniel Sagenschneider
 */
public class LocalRunExtension implements BeforeAllCallback, AfterAllCallback {

	/**
	 * Folder of the project, holding what the build describes.
	 */
	private Path project = Path.of("");

	/**
	 * Seed data, or <code>null</code> for the application's own.
	 */
	private Path seed = null;

	/**
	 * Port of the emulator.
	 */
	private int emulatorPort = LocalRun.TEST_EMULATOR_PORT;

	/**
	 * Receives what is being done, and each line the application writes.
	 */
	private Consumer<String> output = System.out::println;

	/**
	 * {@link LocalRun}, while running.
	 */
	private LocalRun run;

	/**
	 * Loads other seed data, such as the black box tests' own.
	 *
	 * @param seed Folder of the seed data.
	 * @return <code>this</code>.
	 */
	public LocalRunExtension seed(Path seed) {
		this.seed = seed;
		return this;
	}

	/**
	 * Runs the application of another project.
	 *
	 * @param project Folder of the project, or of the application holding it.
	 * @return <code>this</code>.
	 */
	public LocalRunExtension project(Path project) {
		this.project = project;
		return this;
	}

	/**
	 * Runs on the emulator of another port.
	 *
	 * @param port Port of the emulator.
	 * @return <code>this</code>.
	 */
	public LocalRunExtension emulatorPort(int port) {
		this.emulatorPort = port;
		return this;
	}

	/**
	 * Receives what is being done, and each line the application writes.
	 *
	 * @param output Receives each line.
	 * @return <code>this</code>.
	 */
	public LocalRunExtension output(Consumer<String> output) {
		this.output = output;
		return this;
	}

	/**
	 * Starts the application.
	 *
	 * @throws Exception If fails to start, naming its {@link LocalRun.Status}.
	 */
	public void start() throws Exception {
		RunDescription description = RunDescription.find(this.project);
		LocalRun.Configuration configuration = description
				.configure(description.getProject().resolve("target").resolve("officebuild").resolve("test-run"),
						this.output)
				.emulator(AwsEmulator.getConfiguredMode(), this.emulatorPort).port(0).lines(this.output);
		if (this.seed != null) {
			configuration.seed(this.seed.toAbsolutePath().normalize());
		}
		try {
			this.run = LocalRun.start(configuration);
		} catch (LocalRun.RunFailure ex) {
			throw new IllegalStateException(ex.getStatus().getName() + ": " + ex.getMessage(), ex);
		}
	}

	/**
	 * Stops the application, leaving the emulator running.
	 */
	public void stop() {
		if (this.run != null) {
			this.run.close();
			this.run = null;
		}
	}

	/**
	 * Obtains the address of the application.
	 *
	 * @return Address, such as <code>https://localhost:40123</code>.
	 */
	public URI getUrl() {
		return URI.create(this.running().getAddress());
	}

	/**
	 * Obtains the {@link LocalFunctionUrl}, such as for a client to trust its
	 * certificate.
	 *
	 * @return {@link LocalFunctionUrl}.
	 */
	public LocalFunctionUrl getFunctionUrl() {
		return this.running().getUrl();
	}

	/**
	 * Obtains the emulator, such as to check what the application stored.
	 *
	 * @return {@link AwsEmulator}.
	 */
	public AwsEmulator getEmulator() {
		return this.running().getEmulator();
	}

	private LocalRun running() {
		if (this.run == null) {
			throw new IllegalStateException("The application is not running. Register the extension with "
					+ "@RegisterExtension on a static field");
		}
		return this.run;
	}

	/*
	 * ===================== Extension =========================
	 */

	@Override
	public void beforeAll(ExtensionContext context) throws Exception {
		this.start();
	}

	@Override
	public void afterAll(ExtensionContext context) throws Exception {
		this.stop();
	}

}
