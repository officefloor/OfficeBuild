package net.officefloor.build.maven.run;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import net.officefloor.build.deployer.Deployer;
import net.officefloor.cloud.awsemulator.lambda.LocalFunctionUrl;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;

/**
 * <p>
 * Runs the application locally, as on AWS: starts AWS Emulator afresh, deploys
 * what the function uses, loads the seed data, puts back the usage lines of
 * the change, then starts the function behind a local function URL serving
 * the front end.
 * <p>
 * Each failure has a fixed {@link Status}, with a message saying what is
 * wrong, so a tool can act on the status and give the message to the AI.
 *
 * @author Daniel Sagenschneider
 */
public class LocalRun implements AutoCloseable {

	/**
	 * Status of a run, fixed so a tool can act on it.
	 */
	public enum Status {

		/**
		 * AWS Emulator did not start.
		 */
		EMULATOR_NOT_STARTED,

		/**
		 * The application's stacks did not deploy to the emulator.
		 */
		DEPLOY_FAILED,

		/**
		 * The seed data did not load, as written. The message says what to
		 * correct.
		 */
		SEED_NOT_LOADED,

		/**
		 * The usage lines kept could not be put back.
		 */
		USAGE_NOT_RESTORED,

		/**
		 * The application did not start.
		 */
		APPLICATION_NOT_STARTED,

		/**
		 * The application is running.
		 */
		RUNNING;

		/**
		 * Obtains the name given to tools.
		 *
		 * @return Name, such as <code>seed_not_loaded</code>.
		 */
		public String getName() {
			return this.name().toLowerCase(java.util.Locale.ROOT);
		}
	}

	/**
	 * Failure of a run, with its {@link Status}.
	 */
	public static class RunFailure extends Exception {

		private static final long serialVersionUID = 1L;

		private final Status status;

		private RunFailure(Status status, String message, Throwable cause) {
			super(message, cause);
			this.status = status;
		}

		/**
		 * Obtains the status.
		 *
		 * @return {@link Status}.
		 */
		public Status getStatus() {
			return this.status;
		}
	}

	/**
	 * Configuration of a run.
	 */
	public static class Configuration {

		Path deployment;

		String application;

		List<String> classPath = List.of();

		Path frontEnd = null;

		Path seed;

		UsageFiles usage = null;

		Path work;

		LocalEmulator.Mode emulatorMode = LocalEmulator.Mode.AUTO;

		int emulatorPort = 9297;

		int port = 8443;

		Consumer<String> progress = (message) -> {
		};

		Consumer<String> lines = (line) -> {
		};

		Clock clock = Clock.systemUTC();

		/**
		 * Instantiate.
		 *
		 * @param deployment  Deployment the key command wrote.
		 * @param application Name of the application, naming its stacks.
		 * @param classPath   Class path of the function.
		 * @param seed        The application's seed folder.
		 * @param work        Folder for the run's own files.
		 */
		public Configuration(Path deployment, String application, List<String> classPath, Path seed, Path work) {
			this.deployment = deployment;
			this.application = application;
			this.classPath = List.copyOf(classPath);
			this.seed = seed;
			this.work = work;
		}

		/**
		 * Serves a front end's built files.
		 *
		 * @param frontEnd Folder of the built files.
		 * @return <code>this</code>.
		 */
		public Configuration frontEnd(Path frontEnd) {
			this.frontEnd = frontEnd;
			return this;
		}

		/**
		 * Keeps the usage lines, and puts back those kept.
		 *
		 * @param usage {@link UsageFiles}.
		 * @return <code>this</code>.
		 */
		public Configuration usage(UsageFiles usage) {
			this.usage = usage;
			return this;
		}

		/**
		 * Specifies how the emulator runs.
		 *
		 * @param mode {@link LocalEmulator.Mode}.
		 * @param port Port of the emulator.
		 * @return <code>this</code>.
		 */
		public Configuration emulator(LocalEmulator.Mode mode, int port) {
			this.emulatorMode = mode;
			this.emulatorPort = port;
			return this;
		}

		/**
		 * Specifies the port the application is on.
		 *
		 * @param port Port, or 0 for any free port.
		 * @return <code>this</code>.
		 */
		public Configuration port(int port) {
			this.port = port;
			return this;
		}

		/**
		 * Receives what is being done.
		 *
		 * @param progress Receives each step.
		 * @return <code>this</code>.
		 */
		public Configuration progress(Consumer<String> progress) {
			this.progress = progress;
			return this;
		}

		/**
		 * Receives each line the application writes, as written to its log
		 * group.
		 *
		 * @param lines Receives each line.
		 * @return <code>this</code>.
		 */
		public Configuration lines(Consumer<String> lines) {
			this.lines = lines;
			return this;
		}
	}

	/**
	 * File of the application's certificate, made for each run, so a browser can
	 * trust only it.
	 */
	public static final String CERTIFICATE_FILE = "certificate.pem";

	/**
	 * File describing the running application, so others find it: its
	 * <code>address</code>, <code>logGroup</code> and <code>emulatorPort</code>.
	 */
	public static final String RUN_FILE = "run.json";

	/**
	 * Starts the application.
	 *
	 * @param configuration {@link Configuration}.
	 * @return {@link LocalRun}, once running.
	 * @throws RunFailure If fails, with its {@link Status}.
	 */
	public static LocalRun start(Configuration configuration) throws RunFailure {
		LocalRun run = new LocalRun(configuration);
		try {
			run.start();
			return run;
		} catch (RunFailure ex) {
			run.close();
			throw ex;
		}
	}

	private final Configuration configuration;

	private LocalEmulator emulator;

	private CloudWatchLogsClient logs;

	private LogGroupWriter logGroup;

	private FunctionProcess function;

	private LocalFunctionUrl url;

	private String address;

	private LocalRun(Configuration configuration) {
		this.configuration = configuration;
	}

	private void start() throws RunFailure {
		Configuration config = this.configuration;

		// The emulator, afresh
		try {
			this.emulator = LocalEmulator.start(config.emulatorMode, config.emulatorPort,
					config.work.resolve("aws-emulator.log"), config.progress);
		} catch (Exception ex) {
			throw new RunFailure(Status.EMULATOR_NOT_STARTED, "AWS Emulator did not start: " + ex.getMessage(), ex);
		}

		// What the function uses, and the seed data
		Deployer.LocalResult deployed;
		try {
			int port = (config.port == 0) ? FunctionProcess.freePort() : config.port;
			this.address = "https://localhost:" + port;
			deployed = new Deployer(new Deployer.Configuration(config.deployment, config.application,
					LocalEmulator.REGION, this.emulator.getAccess()).progress(config.progress)
					.timing(java.time.Duration.ofMillis(200), java.time.Duration.ofMinutes(5)))
					.deployLocally(this.address, config.seed);
		} catch (Deployer.SeedNotLoadedException ex) {
			throw new RunFailure(Status.SEED_NOT_LOADED, ex.getMessage(), ex);
		} catch (Exception ex) {
			throw new RunFailure(Status.DEPLOY_FAILED,
					"Deploying " + config.application + " to AWS Emulator failed: " + ex.getMessage(), ex);
		}
		Deployer.LocalResult.Function described = deployed.getFunction();
		if (described == null) {
			throw new RunFailure(Status.DEPLOY_FAILED, config.application + " has no function to run", null);
		}

		// Usage kept during the change, back in the log group
		if (described.getLogGroup() != null) {
			try {
				this.logs = this.emulator.configure(CloudWatchLogsClient.builder()).build();
				this.logGroup = new LogGroupWriter(this.logs, described.getLogGroup(), config.clock,
						config.progress);
				if (config.usage != null) {
					List<UsageFiles.Line> kept = config.usage.putBack();
					for (UsageFiles.Line line : kept) {
						this.logGroup.write(line.time, line.text);
					}
					this.logGroup.flush();
					if (!kept.isEmpty()) {
						config.progress.accept("Put back " + kept.size() + " usage lines");
					}
				}
			} catch (Exception ex) {
				throw new RunFailure(Status.USAGE_NOT_RESTORED,
						"The usage kept could not be put back: " + ex.getMessage(), ex);
			}
		}

		// The function, as on Lambda, behind its function URL
		try {
			Path runner = FunctionProcess.writeRunner(config.work.resolve("runner"));
			Map<String, String> environment = new LinkedHashMap<>(this.emulator.getEnvironment());
			environment.putAll(described.getEnvironment());
			String password = this.emulator.writeTrustStore(config.work.resolve("truststore.p12"));
			String trust = "-Djavax.net.ssl.trustStore=" + config.work.resolve("truststore.p12")
					+ " -Djavax.net.ssl.trustStoreType=PKCS12 -Djavax.net.ssl.trustStorePassword=" + password;
			String options = environment.get("JAVA_TOOL_OPTIONS");
			environment.put("JAVA_TOOL_OPTIONS", ((options == null) || options.isBlank()) ? trust : options + " " + trust);
			config.progress.accept("Starting " + config.application);
			this.function = new FunctionProcess(described.getHandler(), config.classPath, runner, environment,
					this::line);
			LocalFunctionUrl.Configuration url = new LocalFunctionUrl.Configuration(this.function)
					.port(Integer.parseInt(this.address.substring(this.address.lastIndexOf(':') + 1)));
			if (deployed.isFrontEnd() && (config.frontEnd != null)) {
				url.frontEnd(config.frontEnd, deployed.getFunctionPaths().toArray(String[]::new));
			}
			this.url = new LocalFunctionUrl(url);
			this.writeCertificate(config.work.resolve(CERTIFICATE_FILE));
			Map<String, Object> running = new LinkedHashMap<>();
			running.put("address", this.address);
			running.put("emulatorPort", config.emulatorPort);
			if (described.getLogGroup() != null) {
				running.put("logGroup", described.getLogGroup());
			}
			Files.writeString(config.work.resolve(RUN_FILE),
					new tools.jackson.databind.ObjectMapper().writeValueAsString(running));
		} catch (Exception ex) {
			throw new RunFailure(Status.APPLICATION_NOT_STARTED,
					config.application + " did not start: " + ex.getMessage(), ex);
		}
		config.progress.accept("Running " + config.application + " at " + this.address);
	}

	/**
	 * Takes a line the function wrote: a usage line is kept, and every line
	 * goes to the log group.
	 */
	private void line(String line) {
		String logged = line;
		if (this.configuration.usage != null) {
			try {
				Optional<String> usage = this.configuration.usage.keep(line);
				if (usage.isPresent()) {
					logged = usage.get();
				}
			} catch (Exception ex) {
				this.configuration.progress.accept("Failed to keep a usage line: " + ex.getMessage());
			}
		}
		if (this.logGroup != null) {
			this.logGroup.write(logged);
		}
		this.configuration.lines.accept(logged);
	}

	/**
	 * Writes the application's certificate, so a browser can trust only it.
	 */
	private void writeCertificate(Path file) throws Exception {
		List<String> pem = new ArrayList<>();
		for (TrustManager manager : this.url.getTrustManagers()) {
			if (manager instanceof X509TrustManager) {
				for (X509Certificate certificate : ((X509TrustManager) manager).getAcceptedIssuers()) {
					pem.add("-----BEGIN CERTIFICATE-----\n"
							+ Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
									.encodeToString(certificate.getEncoded())
							+ "\n-----END CERTIFICATE-----\n");
				}
			}
		}
		Files.createDirectories(file.getParent());
		Files.writeString(file, String.join("", pem));
	}

	/**
	 * Obtains the address the application is at.
	 *
	 * @return Address, such as <code>https://localhost:8443</code>.
	 */
	public String getAddress() {
		return this.address;
	}

	/**
	 * Obtains the {@link LocalFunctionUrl}, such as for a client to trust it.
	 *
	 * @return {@link LocalFunctionUrl}.
	 */
	public LocalFunctionUrl getUrl() {
		return this.url;
	}

	/**
	 * Indicates whether the application is still running.
	 *
	 * @return <code>true</code> if running.
	 */
	public boolean isAlive() {
		return (this.function != null) && this.function.isAlive();
	}

	@Override
	public void close() {
		try {
			Files.deleteIfExists(this.configuration.work.resolve(RUN_FILE));
		} catch (Exception ex) {
			// Gone with the run
		}
		for (AutoCloseable closing : new AutoCloseable[] { this.url, this.function, this.logGroup, this.logs,
				this.emulator }) {
			if (closing != null) {
				try {
					closing.close();
				} catch (Exception ex) {
					this.configuration.progress.accept("Failed to stop: " + ex.getMessage());
				}
			}
		}
	}

}
