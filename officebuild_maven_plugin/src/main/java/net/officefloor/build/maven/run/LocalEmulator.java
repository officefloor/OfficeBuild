package net.officefloor.build.maven.run;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.cloud.awsemulator.AbstractAwsEmulatorJunit;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.profiles.Profile;
import software.amazon.awssdk.profiles.ProfileFile;
import software.amazon.awssdk.profiles.ProfileProperty;
import software.amazon.awssdk.regions.Region;

/**
 * <p>
 * AWS Emulator, started afresh for a run of the application, and stopped with
 * it. It holds everything in memory, so each run starts the same way.
 * <p>
 * Runs the installed emulator, as in OfficeAssistant's image, otherwise the
 * emulator in Docker, as OfficeCloud's tests do. Either way it is reachable
 * only on loopback, with telemetry off.
 *
 * @author Daniel Sagenschneider
 */
public class LocalEmulator implements AutoCloseable {

	/**
	 * How the emulator is run.
	 */
	public enum Mode {

		/**
		 * The installed emulator if found, otherwise Docker.
		 */
		AUTO,

		/**
		 * The installed <code>aws-emulator</code>.
		 */
		INSTALLED,

		/**
		 * The emulator in Docker.
		 */
		DOCKER
	}

	/**
	 * Region of the emulator, which keeps every Region as one.
	 */
	public static final Region REGION = Region.US_EAST_1;

	/**
	 * Where the emulator's package installs it.
	 */
	private static final Path PACKAGE_INSTALL = Path.of("/opt/aws-emulator/bin/aws-emulator");

	/**
	 * Longest to wait for the emulator to answer.
	 */
	private static final Duration START_TIMEOUT = Duration.ofMinutes(2);

	/**
	 * Finds the installed emulator.
	 *
	 * @return Installed emulator, or empty if not installed.
	 */
	public static Optional<Path> findInstalled() {
		String path = System.getenv("PATH");
		if (path != null) {
			for (String folder : path.split(java.io.File.pathSeparator)) {
				Path candidate = Path.of(folder, "aws-emulator");
				if (Files.isExecutable(candidate)) {
					return Optional.of(candidate);
				}
			}
		}
		return Files.isExecutable(PACKAGE_INSTALL) ? Optional.of(PACKAGE_INSTALL) : Optional.empty();
	}

	/**
	 * Directory the emulator writes its files to for a port.
	 *
	 * @param port Port.
	 * @return Directory.
	 */
	public static Path directory(int port) {
		return Path.of(System.getProperty("user.home"), ".aws", "emulator", String.valueOf(port));
	}

	/**
	 * Starts the emulator afresh.
	 *
	 * @param mode     {@link Mode}.
	 * @param port     Port.
	 * @param log      File for the installed emulator's output.
	 * @param progress Receives what is being done.
	 * @return {@link LocalEmulator}, once it answers.
	 * @throws Exception If fails to start.
	 */
	public static LocalEmulator start(Mode mode, int port, Path log, Consumer<String> progress) throws Exception {
		Path directory = directory(port);
		Files.createDirectories(directory);

		// This run's files are written afresh, so none of an earlier run is read
		for (String file : List.of("ca.pem", "emulator_credentials", "config")) {
			Files.deleteIfExists(directory.resolve(file));
		}

		// Start it
		Optional<Path> installed = (mode == Mode.DOCKER) ? Optional.empty() : findInstalled();
		if ((mode == Mode.INSTALLED) && installed.isEmpty()) {
			throw new IllegalStateException("AWS Emulator is not installed");
		}
		Process process = null;
		String container = null;
		if (installed.isPresent()) {
			progress.accept("Starting AWS Emulator");
			Files.createDirectories(log.getParent());
			process = new ProcessBuilder(installed.get().toString(), "-p", String.valueOf(port), "-t", "off")
					.redirectErrorStream(true).redirectOutput(log.toFile()).start();
		} else {
			progress.accept("Starting AWS Emulator in Docker");
			container = AbstractAwsEmulatorJunit.getContainerName(port);
			removeContainer(container);
			AbstractAwsEmulatorJunit.startAwsEmulator(port, 0, null);
		}
		LocalEmulator emulator = new LocalEmulator(port, process, container);
		try {
			emulator.awaitReady(directory, START_TIMEOUT);
			return emulator;
		} catch (Exception ex) {
			emulator.close();
			throw ex;
		}
	}

	/**
	 * Connects to the emulator a run started, without stopping it when closed.
	 *
	 * @param port Port of the emulator.
	 * @return {@link LocalEmulator}.
	 * @throws Exception If it does not answer.
	 */
	public static LocalEmulator connect(int port) throws Exception {
		LocalEmulator emulator = new LocalEmulator(port, null, null);
		emulator.awaitReady(directory(port), Duration.ofSeconds(5));
		return emulator;
	}

	/**
	 * Removes a container, if there.
	 */
	private static void removeContainer(String container) throws Exception {
		new ProcessBuilder("docker", "rm", "--force", container).redirectErrorStream(true)
				.redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
	}

	private final int port;

	private final Process process;

	private final String container;

	private TrustManager[] trustManagers;

	private String accessKeyId;

	private String secretAccessKey;

	private LocalEmulator(int port, Process process, String container) {
		this.port = port;
		this.process = process;
		this.container = container;
	}

	/**
	 * Waits until the emulator answers, then loads this run's certificate and
	 * keys. Keys are never logged.
	 */
	private void awaitReady(Path directory, Duration timeout) throws Exception {
		Path ca = directory.resolve("ca.pem");
		Path credentials = directory.resolve("emulator_credentials");
		URI health = this.getEndpoint().resolve("/__admin/health");
		long end = System.currentTimeMillis() + timeout.toMillis();
		Exception last = null;
		while (System.currentTimeMillis() < end) {
			if ((this.process != null) && !this.process.isAlive()) {
				throw new IllegalStateException("AWS Emulator stopped as it started, with exit code "
						+ this.process.exitValue());
			}
			try {
				if (Files.isRegularFile(ca) && Files.isRegularFile(credentials)) {
					TrustManager[] trust = trust(ca);
					SSLContext ssl = SSLContext.getInstance("TLS");
					ssl.init(null, trust, null);
					HttpResponse<String> response = HttpClient.newBuilder().sslContext(ssl)
							.connectTimeout(Duration.ofSeconds(5)).build()
							.send(HttpRequest.newBuilder(health).timeout(Duration.ofSeconds(5)).GET().build(),
									HttpResponse.BodyHandlers.ofString());
					if ((response.statusCode() == 200) && "ok".equals(response.body().trim())) {
						ProfileFile profiles = ProfileFile.builder().content(credentials)
								.type(ProfileFile.Type.CREDENTIALS).build();
						Map<String, Profile> all = profiles.profiles();
						Profile profile = all.containsKey("default") ? all.get("default")
								: all.values().iterator().next();
						this.accessKeyId = profile.property(ProfileProperty.AWS_ACCESS_KEY_ID).orElseThrow();
						this.secretAccessKey = profile.property(ProfileProperty.AWS_SECRET_ACCESS_KEY).orElseThrow();
						this.trustManagers = trust;
						return;
					}
				}
			} catch (Exception ex) {
				last = ex; // not ready yet
			}
			Thread.sleep(200);
		}
		throw new IllegalStateException("AWS Emulator did not answer within " + timeout.toSeconds()
				+ " seconds" + ((last != null) ? ": " + last.getMessage() : ""));
	}

	/**
	 * Loads trust of only the certificates in a file.
	 */
	private static TrustManager[] trust(Path ca) throws Exception {
		KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
		keyStore.load(null, null);
		int index = 0;
		for (Certificate certificate : certificates(ca)) {
			keyStore.setCertificateEntry("aws-emulator-" + (index++), certificate);
		}
		TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
		factory.init(keyStore);
		return factory.getTrustManagers();
	}

	/**
	 * Reads the certificates of a PEM file.
	 */
	private static Collection<? extends Certificate> certificates(Path pem) throws Exception {
		try (InputStream input = Files.newInputStream(pem)) {
			Collection<? extends Certificate> certificates = CertificateFactory.getInstance("X.509")
					.generateCertificates(input);
			if (certificates.isEmpty()) {
				throw new IllegalStateException("No certificate in " + pem);
			}
			return certificates;
		}
	}

	/**
	 * Obtains the endpoint.
	 *
	 * @return Endpoint, named <code>localhost</code> as its certificate is.
	 */
	public URI getEndpoint() {
		return URI.create("https://localhost:" + this.port);
	}

	/**
	 * Obtains the trust of this run's certificate.
	 *
	 * @return {@link TrustManager} instances.
	 */
	public TrustManager[] getTrustManagers() {
		return this.trustManagers;
	}

	/**
	 * Obtains the environment for a program reaching the emulator, as the AWS SDK
	 * reads it. Only for a program this run starts: it holds this run's keys.
	 *
	 * @return Environment variables.
	 */
	public Map<String, String> getEnvironment() {
		return Map.of("AWS_ENDPOINT_URL", this.getEndpoint().toString(), "AWS_ACCESS_KEY_ID", this.accessKeyId,
				"AWS_SECRET_ACCESS_KEY", this.secretAccessKey, "AWS_REGION", REGION.id(), "AWS_DEFAULT_REGION",
				REGION.id(), "AWS_EC2_METADATA_DISABLED", "true");
	}

	/**
	 * <p>
	 * Writes a trust store holding the JDK's certificates with this run's
	 * certificate added, so a program trusts the emulator and still every other
	 * site.
	 * <p>
	 * Holds only public certificates, so its password is the JDK's usual one.
	 *
	 * @param file Trust store file to write, in PKCS 12.
	 * @return Password of the trust store.
	 * @throws Exception If fails to write.
	 */
	public String writeTrustStore(Path file) throws Exception {
		String password = "changeit";
		KeyStore trustStore = KeyStore.getInstance("PKCS12");
		Path cacerts = Path.of(System.getProperty("java.home"), "lib", "security", "cacerts");
		try (InputStream input = Files.newInputStream(cacerts)) {
			KeyStore jdk = KeyStore.getInstance(KeyStore.getDefaultType());
			jdk.load(input, password.toCharArray());
			trustStore.load(null, null);
			for (String alias : java.util.Collections.list(jdk.aliases())) {
				if (jdk.isCertificateEntry(alias)) {
					trustStore.setCertificateEntry(alias, jdk.getCertificate(alias));
				}
			}
		}
		int index = 0;
		for (Certificate certificate : certificates(directory(this.port).resolve("ca.pem"))) {
			trustStore.setCertificateEntry("aws-emulator-" + (index++), certificate);
		}
		Files.createDirectories(file.getParent());
		try (java.io.OutputStream output = Files.newOutputStream(file)) {
			trustStore.store(output, password.toCharArray());
		}
		return password;
	}

	/**
	 * Obtains the {@link AwsAccess} reaching the emulator.
	 *
	 * @return {@link AwsAccess}.
	 */
	public AwsAccess getAccess() {
		LocalEmulator emulator = this;
		return new AwsAccess() {

			@Override
			public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder,
					Region region) {
				return emulator.configure(builder);
			}

			@Override
			public Optional<URI> getEndpoint() {
				return Optional.of(emulator.getEndpoint());
			}
		};
	}

	/**
	 * Configures an AWS SDK client to reach the emulator.
	 *
	 * @param <B>     Builder type.
	 * @param <C>     Client type.
	 * @param builder Builder.
	 * @return The builder.
	 */
	public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder) {
		TrustManager[] trust = this.trustManagers;
		builder.endpointOverride(this.getEndpoint());
		builder.region(REGION);
		builder.credentialsProvider(
				StaticCredentialsProvider.create(AwsBasicCredentials.create(this.accessKeyId, this.secretAccessKey)));
		builder.httpClientBuilder(UrlConnectionHttpClient.builder().tlsTrustManagersProvider(() -> trust));
		builder.overrideConfiguration(
				(override) -> override.putAdvancedOption(SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, true));
		return builder;
	}

	@Override
	public void close() throws Exception {
		if (this.process != null) {
			this.process.destroy();
			if (!this.process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
				this.process.destroyForcibly();
			}
		}
		if (this.container != null) {
			removeContainer(this.container);
		}
	}

}
