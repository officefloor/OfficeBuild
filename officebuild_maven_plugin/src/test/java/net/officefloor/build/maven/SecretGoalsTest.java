package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.ComponentDefinition;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import tools.jackson.databind.ObjectMapper;

/**
 * Tests the goals for the secrets the person gives as the release goes live:
 * <code>secrets</code>, listing which are in AWS, and
 * <code>provide-secret</code>, saving one straight there.
 *
 * @author Daniel Sagenschneider
 */
public class SecretGoalsTest {

	private static final String PATH = "/officecloud/goal-secrets";

	@RegisterExtension
	@Order(1)
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	private static final List<ComponentPlugIns.Used> USED = List.of(
			new ComponentPlugIns.Used("base", "net.officefloor.test", "testcloud_base", "net.officefloor.test:testcloud_provider",
					Map.of("name", "base", "installer", "net.officefloor.build.maven.plugin.BaseInstaller")),
			new ComponentPlugIns.Used("provider", "net.officefloor.test", "testcloud_provider", null,
					Map.of("name", "provider", "installer", "net.officefloor.build.maven.plugin.ProviderInstaller",
							"requires", List.of("base"))),
			new ComponentPlugIns.Used("filed", "net.officefloor.test", "testcloud_filed", null,
					Map.of("name", "filed", "installer", "net.officefloor.build.maven.plugin.FileInstaller")));

	private final List<String> infos = new ArrayList<>();

	/**
	 * The application as built, reading the secrets.
	 */
	private static void built(Path base) throws Exception {
		CloudFormationTemplate app = new CloudFormationTemplate();
		app.secretsPath(PATH);
		app.requireSecret("base.provider.secret", CloudFormationTemplate.SecretSource.PROVIDED, "Client secret");
		app.requireSecret("filed.key", CloudFormationTemplate.SecretSource.PROVIDED, "Key");
		app.requireSecret("filed.key_id", CloudFormationTemplate.SecretSource.PROVIDED, "Key id");
		app.requireSecret("other.token", CloudFormationTemplate.SecretSource.PROVIDED, "Other token");
		app.requireSecret("sessions.key", CloudFormationTemplate.SecretSource.GENERATED_KEY, "Sessions");
		Path definition = base.resolve(ComponentDefinition.FOLDER_LOCATIONS.get(0));
		Files.createDirectories(definition.getParent());
		Files.writeString(definition, ComponentDefinition.write(app, "app"));
	}

	private <M extends AbstractAwsComponentMojo> M mojo(M mojo, String name, Path base) {
		mojo.name = name;
		mojo.resourcesDirectory = base.resolve("src/main/resources").toFile();
		String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		mojo.classpathElements = Arrays.asList(classPath.split(File.pathSeparator));
		mojo.used = USED;
		mojo.pomFile = base.resolve("pom.xml");
		mojo.baseDirectory = base.toFile();
		mojo.environment = "production";
		mojo.components = List.of(new File("."));
		mojo.application = "goal-secrets";
		mojo.region = "us-east-1";
		mojo.access = emulatorAccess();
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		return mojo;
	}

	private ProvideSecretMojo provide(String name, String need, String secret, Path file, Path base) {
		ProvideSecretMojo mojo = mojo(new ProvideSecretMojo(), name, base);
		mojo.need = need;
		mojo.file = (file != null) ? file.toFile() : null;
		mojo.environmentVariables = (variable) -> ProvideSecretMojo.SECRET_VARIABLE.equals(variable) ? secret : null;
		return mojo;
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> answer() {
		String line = this.infos.stream().filter((info) -> info.startsWith(AbstractComponentMojo.ANSWER_LINE))
				.reduce((first, last) -> last).orElseThrow();
		return new ObjectMapper().readValue(line.substring(AbstractComponentMojo.ANSWER_LINE.length()), Map.class);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> secrets(Path base) throws Exception {
		mojo(new SecretsMojo(), null, base).execute();
		return this.answer();
	}

	@SuppressWarnings("unchecked")
	private static List<String> states(Map<String, Object> answer, String list, String key) {
		return ((List<Map<String, Object>>) answer.get(list)).stream()
				.map((entry) -> entry.get(key) + ":" + entry.get("state")).toList();
	}

	@UsesAwsEmulatorTest
	public void savesWhatThePersonGives(@TempDir Path base) throws Exception {
		built(base);

		// Nothing in AWS yet
		Map<String, Object> listed = this.secrets(base);
		assertEquals(SecretsMojo.SECRETS, listed.get("status"));
		assertEquals(List.of("client-secret:missing", "key-file:missing"), states(listed, "needs", "id"));
		assertEquals(List.of("other.token:missing"), states(listed, "others", "secret"));
		assertEquals(3, listed.get("missing"));

		// A secret typed, straight to AWS, its value never told
		provide("provider", "client-secret", " typed-secret ", null, base).execute();
		assertEquals(ProvideSecretMojo.SAVED, this.answer().get("status"));
		assertEquals(List.of("base.provider.secret"), this.answer().get("secrets"));
		assertEquals("typed-secret", parameter(PATH + "/base.provider.secret"));
		assertTrue(this.infos.stream().noneMatch((info) -> info.contains("typed-secret")), "Value never told");

		// A file, read by the component's own code into its secrets
		Path file = base.resolve("AuthKey.p8");
		Files.writeString(file, "not a key");
		provide("filed", "key-file", null, file, base).execute();
		assertEquals(ProvideSecretMojo.NOT_VALID, this.answer().get("status"));
		assertEquals("That is not the key file", this.answer().get("message"));
		Files.writeString(file, "KEY ABC123 secret-key-content");
		provide("filed", "key-file", null, file, base).execute();
		assertEquals(List.of("filed.key", "filed.key_id"), this.answer().get("secrets"));
		assertEquals("secret-key-content", parameter(PATH + "/filed.key"));
		assertEquals("ABC123", parameter(PATH + "/filed.key_id"));

		// Now only the other is missing
		listed = this.secrets(base);
		assertEquals(List.of("client-secret:in_aws", "key-file:in_aws"), states(listed, "needs", "id"));
		assertEquals(1, listed.get("missing"));

		// A setting, or nothing typed, is never saved here
		provide("provider", "domain", "x", null, base).execute();
		assertEquals(ProvideSecretMojo.NOT_SECRET, this.answer().get("status"));
		provide("provider", "client-secret", " ", null, base).execute();
		assertEquals(ProvideSecretMojo.NOT_VALID, this.answer().get("status"));
	}

	@UsesAwsEmulatorTest
	public void notConnected(@TempDir Path base) throws Exception {
		built(base);
		SecretsMojo mojo = mojo(new SecretsMojo(), null, base);
		mojo.access = new AwsAccess() {

			@Override
			public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder,
					Region region) {
				return builder;
			}

			@Override
			public Optional<URI> getEndpoint() {
				return Optional.empty();
			}

			@Override
			public software.amazon.awssdk.auth.credentials.AwsCredentialsProvider getCredentials() {
				return () -> {
					throw new IllegalStateException("Not signed in");
				};
			}
		};
		assertThrows(MojoFailureException.class, () -> mojo.execute());
		assertEquals(AbstractAwsComponentMojo.NOT_CONNECTED, this.answer().get("status"));
	}

	private static String parameter(String name) {
		try (SsmClient ssm = emulator.client(SsmClient.builder())) {
			return ssm.getParameter((request) -> request.name(name).withDecryption(true)).parameter().value();
		}
	}

	private static AwsAccess emulatorAccess() {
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

			@Override
			public software.amazon.awssdk.auth.credentials.AwsCredentialsProvider getCredentials() {
				return emulator.getCredentialsProvider();
			}
		};
	}

}
