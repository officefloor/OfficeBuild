package net.officefloor.build.run;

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

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Deployer;
import net.officefloor.cloud.awsemulator.AwsEmulator;
import net.officefloor.cloud.awsemulator.lambda.FunctionInvoker;
import net.officefloor.cloud.awsemulator.lambda.LocalFunctionUrl;
import net.officefloor.cloud.cloudformation.LocalMessages;
import net.officefloor.cloud.cloudformation.SessionLookupType;
import net.officefloor.cloud.database.DatabaseConnect;
import net.officefloor.cloud.database.DsqlDeployment;
import net.officefloor.cloud.database.MigrationException;
import net.officefloor.cloud.database.local.LocalDatabase;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;

/**
 * <p>
 * Runs the application locally, as on AWS: ensures AWS Emulator is running,
 * removes what the application deployed to it before, deploys what the
 * function uses, loads the seed data, puts back the usage lines of the change,
 * then starts the function behind a local function URL serving the front end.
 * <p>
 * The emulator is kept running, as the tests keep it, so each run starts
 * quickly. Removing what was deployed is the deployer's own removal, as on AWS.
 * Should removing or deploying fail, other than by the seed data, the emulator
 * is restarted clean and the application deployed once more, so what was left
 * by an earlier run never changes what is tried.
 * <p>
 * It is the one way an application runs locally: <code>officebuild:run</code>,
 * {@link LocalRunExtension} for the black box tests, and {@link RunLocally}
 * from an IDE.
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
		 * The database standing in for DSQL did not start.
		 */
		DATABASE_NOT_STARTED,

		/**
		 * The application's stacks did not deploy to the emulator.
		 */
		DEPLOY_FAILED,

		/**
		 * The database's migrations were not applied, as written. The
		 * {@link RunFailure#getReason()} says why, such as
		 * <code>migration_refused</code>, and the message what to correct.
		 */
		MIGRATION_NOT_APPLIED,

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

		private final String reason;

		private RunFailure(Status status, String message, Throwable cause) {
			this(status, null, message, cause);
		}

		private RunFailure(Status status, String reason, String message, Throwable cause) {
			super(message, cause);
			this.status = status;
			this.reason = reason;
		}

		/**
		 * Obtains the status.
		 *
		 * @return {@link Status}.
		 */
		public Status getStatus() {
			return this.status;
		}

		/**
		 * Obtains the fixed reason within the status, such as
		 * <code>migration_refused</code> for
		 * {@link Status#MIGRATION_NOT_APPLIED}.
		 *
		 * @return Reason, or <code>null</code> if none.
		 */
		public String getReason() {
			return this.reason;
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

		Path requests = null;

		Path work;

		AwsEmulator.Mode emulatorMode = AwsEmulator.Mode.AUTO;

		int emulatorPort = RUN_EMULATOR_PORT;

		LocalDatabase.Mode databaseMode = LocalDatabase.getConfiguredMode();

		/**
		 * Port of the database, or 0 for the emulator's less
		 * {@link LocalRun#DATABASE_PORT_OFFSET}.
		 */
		int databasePort = 0;

		int port = DEFAULT_PORT;

		int debugPort = 0;

		String served = null;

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
		 * Loads other seed data, such as the black box tests' own.
		 *
		 * @param seed Folder of the seed data.
		 * @return <code>this</code>.
		 */
		/**
		 * Serves the application as already deployed to AWS Emulator, in place
		 * of deploying it, as its hosting would on AWS, since AWS Emulator has
		 * none. Nothing deployed is changed, and AWS Emulator is never started
		 * afresh, as that would lose what is deployed.
		 *
		 * @param address Address the application was deployed for, which reaches
		 *                it, such as through a proxy.
		 * @return <code>this</code>.
		 */
		public Configuration served(String address) {
			this.served = address;
			return this;
		}

		public Configuration seed(Path seed) {
			this.seed = seed;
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
		 * Records each request the application answers, adding a line to the
		 * file for each, as {@link RequestRecorder} does.
		 *
		 * @param requests File the requests are added to.
		 * @return <code>this</code>.
		 */
		public Configuration requests(Path requests) {
			this.requests = requests;
			return this;
		}

		/**
		 * Specifies how the emulator runs.
		 *
		 * @param mode {@link AwsEmulator.Mode}.
		 * @param port Port of the emulator.
		 * @return <code>this</code>.
		 */
		public Configuration emulator(AwsEmulator.Mode mode, int port) {
			this.emulatorMode = mode;
			this.emulatorPort = port;
			return this;
		}

		/**
		 * Specifies how the database standing in for DSQL runs, when the
		 * application has one. By default it is as configured, on the
		 * emulator's port less {@link LocalRun#DATABASE_PORT_OFFSET}, so each
		 * emulator has its own.
		 *
		 * @param mode {@link LocalDatabase.Mode}.
		 * @param port Port of the database.
		 * @return <code>this</code>.
		 */
		public Configuration database(LocalDatabase.Mode mode, int port) {
			this.databaseMode = mode;
			this.databasePort = port;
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
		 * Lets a debugger attach to the function, on loopback only.
		 *
		 * @param port Port the debugger attaches to, or 0 for none.
		 * @return <code>this</code>.
		 */
		public Configuration debug(int port) {
			this.debugPort = port;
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
	 * Port of the application run to try it.
	 */
	public static final int DEFAULT_PORT = 8443;

	/**
	 * Port of the emulator an application runs on to try it, apart from the
	 * emulators of tests.
	 */
	public static final int RUN_EMULATOR_PORT = 9497;

	/**
	 * Port of the emulator the black box tests run the application on, apart
	 * from the one it runs on to try it, so testing never changes what is tried.
	 */
	public static final int TEST_EMULATOR_PORT = 9597;

	/**
	 * How far below the emulator's port the database standing in for DSQL is,
	 * such as 5497 for the emulator on 9497.
	 */
	public static final int DATABASE_PORT_OFFSET = 4000;

	/**
	 * Longest to wait for the database to start.
	 */
	private static final java.time.Duration DATABASE_TIMEOUT = java.time.Duration.ofMinutes(1);

	/**
	 * Longest to wait for the emulator to start.
	 */
	private static final java.time.Duration EMULATOR_TIMEOUT = java.time.Duration.ofMinutes(2);

	/**
	 * File of the application's certificate, made for each run, so a browser can
	 * trust only it.
	 */
	public static final String CERTIFICATE_FILE = "certificate.pem";

	/**
	 * File describing the last run of the application, so others find it: its
	 * <code>address</code>, <code>logGroup</code>, <code>emulatorPort</code>,
	 * <code>signIns</code>, the paths where a seed user signs in, and
	 * <code>messages</code>, the path listing the messages it sent people, only
	 * when it can send any.
	 * Kept once it stops, as the emulator keeps its log group, so what the
	 * person did can be asked while the application is stopped, such as while
	 * it is changed.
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

	private AwsEmulator emulator;

	/**
	 * Database standing in for DSQL, or <code>null</code> if the application has
	 * none.
	 */
	private LocalDatabase database;

	private CloudWatchLogsClient logs;

	private LogGroupWriter logGroup;

	private FunctionProcess function;

	private LocalFunctionUrl url;

	/**
	 * Stand ins for what AWS Emulator does not serve, such as Cognito's sign in
	 * page.
	 */
	private List<net.officefloor.cloud.cloudformation.LocalStandInType.Started> standIns = List.of();

	/**
	 * Sessions of the application, to record who made each request, or
	 * <code>null</code> when not recorded.
	 */
	private SessionLookupType.Sessions sessions;

	private String address;

	private LocalRun(Configuration configuration) {
		this.configuration = configuration;
	}

	private void start() throws RunFailure {
		Configuration config = this.configuration;

		// The emulator, kept running
		try {
			this.emulator = AwsEmulator.ensureRunning(config.emulatorMode, config.emulatorPort, 0, null,
					EMULATOR_TIMEOUT, config.progress);
		} catch (Exception ex) {
			throw new RunFailure(Status.EMULATOR_NOT_STARTED, "AWS Emulator did not start: " + ex.getMessage(), ex);
		}

		// What the function uses, and the seed data, in place of what was there
		try {
			int port = (config.port == 0) ? FunctionProcess.freePort() : config.port;
			this.address = "https://localhost:" + port;
		} catch (Exception ex) {
			throw new RunFailure(Status.APPLICATION_NOT_STARTED, "No free port: " + ex.getMessage(), ex);
		}
		// The database standing in for DSQL, kept running, emptied for each run.
		// Served as deployed, it uses the database it was deployed with.
		try {
			if ((config.served == null) && Deployer.isUsing(config.deployment, DsqlDeployment.CLUSTER_TYPE)) {
				int databasePort = (config.databasePort > 0) ? config.databasePort
						: config.emulatorPort - DATABASE_PORT_OFFSET;
				this.database = LocalDatabase.ensureRunning(config.databaseMode, databasePort, DATABASE_TIMEOUT,
						config.progress);
				this.database.clear();
			}
		} catch (Exception ex) {
			throw new RunFailure(Status.DATABASE_NOT_STARTED, "The database did not start: " + ex.getMessage(), ex);
		}

		Deployer.LocalResult deployed;
		try {
			try {
				deployed = this.deploy();
			} catch (Deployer.SeedNotLoadedException ex) {
				throw ex;
			} catch (Exception ex) {
				if (config.served != null) {
					throw ex; // never afresh, as that loses what is deployed
				}
				MigrationException migration = migrationCause(ex);
				if (migration != null) {
					throw new RunFailure(Status.MIGRATION_NOT_APPLIED, migration.getReason().getStatus(),
							migration.getMessage(), migration);
				}

				// Clean, so nothing left before decides what is tried
				config.progress.accept("Starting AWS Emulator afresh, as " + ex.getMessage());
				try {
					this.emulator = AwsEmulator.restart(config.emulatorMode, config.emulatorPort, 0, null,
							EMULATOR_TIMEOUT, config.progress);
				} catch (Exception restartFailure) {
					throw new RunFailure(Status.EMULATOR_NOT_STARTED,
							"AWS Emulator did not start: " + restartFailure.getMessage(), restartFailure);
				}
				if (this.database != null) {
					this.database.clear();
				}
				deployed = this.deploy();
			}
		} catch (Deployer.SeedNotLoadedException ex) {
			throw new RunFailure(Status.SEED_NOT_LOADED, ex.getMessage(), ex);
		} catch (RunFailure ex) {
			throw ex;
		} catch (Exception ex) {
			MigrationException migration = migrationCause(ex);
			if (migration != null) {
				throw new RunFailure(Status.MIGRATION_NOT_APPLIED, migration.getReason().getStatus(),
						migration.getMessage(), migration);
			}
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

		// Stand ins for what the emulator does not serve, such as Cognito's sign in page
		try {
			this.standIns = deployed.startStandIns();
		} catch (Exception ex) {
			throw new RunFailure(Status.APPLICATION_NOT_STARTED,
					"A stand in for running locally did not start: " + ex.getMessage(), ex);
		}

		// The function, as on Lambda, behind its function URL
		try {

			// The function URL first, so the function trusts its certificate
			java.util.concurrent.atomic.AtomicReference<FunctionInvoker> target = new java.util.concurrent.atomic.AtomicReference<>();
			FunctionInvoker started = (event) -> {
				FunctionInvoker invoking = target.get();
				if (invoking == null) {
					throw new java.io.IOException(config.application + " is still starting");
				}
				return invoking.invoke(event);
			};
			LocalFunctionUrl.Configuration url = new LocalFunctionUrl.Configuration(started)
					.port(Integer.parseInt(this.address.substring(this.address.lastIndexOf(':') + 1)));
			if (deployed.isFrontEnd() && (config.frontEnd != null)) {
				url.frontEnd(config.frontEnd, deployed.getFunctionPaths().toArray(String[]::new));
			}
			Map<String, String> standInEnvironment = new LinkedHashMap<>();
			for (net.officefloor.cloud.cloudformation.LocalStandInType.Started standIn : this.standIns) {
				standIn.getRoutes().forEach(url::route);
				standInEnvironment.putAll(standIn.getEnvironment());
			}
			deployed.getSchedules().forEach(url::schedule);
			LocalMessages messages = new LocalMessages(this.standIns);
			if (messages.isCaught()) {
				url.route(LocalMessages.PATH, messages);
			}
			this.url = new LocalFunctionUrl(url);

			Path runner = FunctionProcess.writeRunner(config.work.resolve("runner"));
			Map<String, String> environment = new LinkedHashMap<>(this.emulator.getEnvironment());
			environment.putAll(described.getEnvironment());
			environment.putAll(standInEnvironment);
			if (this.database != null) {
				environment.putAll(DatabaseConnect.localEnvironment(this.database.getTarget()));
			}
			Path trustStore = config.work.resolve("truststore.p12");
			this.emulator.writeTrustStore(trustStore);
			this.trustOwnCertificate(trustStore);
			String password = AwsEmulator.TRUST_STORE_PASSWORD;
			String trust = "-Djavax.net.ssl.trustStore=" + trustStore
					+ " -Djavax.net.ssl.trustStoreType=PKCS12 -Djavax.net.ssl.trustStorePassword=" + password;
			String options = environment.get("JAVA_TOOL_OPTIONS");
			environment.put("JAVA_TOOL_OPTIONS", ((options == null) || options.isBlank()) ? trust : options + " " + trust);
			config.progress.accept("Starting " + config.application);
			this.function = new FunctionProcess(described.getHandler(), config.classPath, runner, environment,
					config.debugPort, this::line);
			if (config.debugPort > 0) {
				config.progress.accept("A debugger attaches to " + config.application + " on port " + config.debugPort);
			}
			FunctionInvoker invoker = this.function;
			if (config.requests != null) {
				this.sessions = deployed.openSessions();
				invoker = new RequestRecorder(this.function, config.requests,
						RequestRecorder.endpoints(config.classPath), this.sessions, config.clock);
			}
			target.set(invoker);
			this.writeCertificate(config.work.resolve(CERTIFICATE_FILE));
			Map<String, Object> running = new LinkedHashMap<>();
			running.put("address", this.address);
			running.put("emulatorPort", config.emulatorPort);
			if (described.getLogGroup() != null) {
				running.put("logGroup", described.getLogGroup());
			}
			running.put("signIns", deployed.getSignIns());
			if (messages.isCaught()) {
				running.put("messages", LocalMessages.LIST);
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
	 * Removes what the application deployed to the emulator before, as it is
	 * removed from AWS, then deploys it.
	 */
	private Deployer.LocalResult deploy() throws Exception {
		Configuration config = this.configuration;
		Deployer deployer = new Deployer(new Deployer.Configuration(config.deployment, config.application,
				this.emulator.getRegion(), access(this.emulator)).progress(config.progress)
				.timing(java.time.Duration.ofMillis(200), java.time.Duration.ofMinutes(5))
				.emulatorAddress(config.served));
		if (config.served != null) {
			return deployer.serveDeployed(config.seed);
		}
		deployer.destroy();

		// The migrations and seed data go to the database standing in for DSQL
		if (this.database == null) {
			return deployer.deployLocally(this.address, config.seed);
		}
		DatabaseConnect.setTarget(this.database.getTarget());
		DatabaseConnect.setLocal(true);
		try {
			return deployer.deployLocally(this.address, config.seed);
		} finally {
			DatabaseConnect.setTarget(null);
			DatabaseConnect.setLocal(false);
		}
	}

	/**
	 * Obtains the {@link MigrationException} that caused a failure.
	 *
	 * @param failure Failure.
	 * @return {@link MigrationException}, or <code>null</code> if not caused by
	 *         one.
	 */
	private static MigrationException migrationCause(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof MigrationException) {
				return (MigrationException) cause;
			}
		}
		return null;
	}

	/**
	 * Obtains the {@link AwsAccess} reaching the emulator.
	 *
	 * @param emulator {@link AwsEmulator}.
	 * @return {@link AwsAccess}.
	 */
	public static AwsAccess access(AwsEmulator emulator) {
		return new AwsAccess() {

			@Override
			public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder,
					Region region) {
				return emulator.configure(builder);
			}

			@Override
			public Optional<java.net.URI> getEndpoint() {
				return Optional.of(emulator.getEndpoint());
			}

			@Override
			public software.amazon.awssdk.auth.credentials.AwsCredentialsProvider getCredentials() {
				return emulator.getCredentialsProvider();
			}
		};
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
	 * Adds the application's own certificate to the function's trust store, so
	 * the function reaches what is served on its origin, such as the stand in
	 * for Cognito's sign in.
	 */
	private void trustOwnCertificate(Path trustStore) throws Exception {
		java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
		char[] password = AwsEmulator.TRUST_STORE_PASSWORD.toCharArray();
		try (java.io.InputStream input = Files.newInputStream(trustStore)) {
			store.load(input, password);
		}
		int index = 0;
		for (TrustManager manager : this.url.getTrustManagers()) {
			if (manager instanceof X509TrustManager) {
				for (X509Certificate certificate : ((X509TrustManager) manager).getAcceptedIssuers()) {
					store.setCertificateEntry("officebuild-local-run-" + (index++), certificate);
				}
			}
		}
		try (java.io.OutputStream output = Files.newOutputStream(trustStore)) {
			store.store(output, password);
		}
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
	 * Obtains the emulator the application runs on, such as for a test to check
	 * what the application stored.
	 *
	 * @return {@link AwsEmulator}.
	 */
	public AwsEmulator getEmulator() {
		return this.emulator;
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

	/**
	 * Stops the application, leaving the emulator running with what was
	 * deployed, so the next run starts quickly and a test can still look.
	 */
	@Override
	public void close() {
		List<AutoCloseable> closings = new ArrayList<>(
				java.util.Arrays.asList(this.url, this.function, this.sessions, this.logGroup, this.logs));
		closings.addAll(this.standIns);
		for (AutoCloseable closing : closings) {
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
