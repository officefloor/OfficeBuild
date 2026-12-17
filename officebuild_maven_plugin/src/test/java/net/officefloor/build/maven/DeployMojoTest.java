package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URI;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.zip.ZipFile;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import net.officefloor.cloud.cloudformation.AfterDeploymentContext;
import net.officefloor.cloud.cloudformation.AfterDeploymentType;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.ComponentDefinition;
import net.officefloor.cloud.cloudformation.Upload;
import net.officefloor.build.deployer.Administrator;
import net.officefloor.build.deployer.AwsAccess;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Tests the <code>deploy</code> and <code>destroy</code> goals.
 *
 * @author Daniel Sagenschneider
 */
public class DeployMojoTest {

	@RegisterExtension
	@Order(1)
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	/**
	 * Writes a component's built definition.
	 */
	private static void definition(Path file, CloudFormationTemplate template, String name) throws Exception {
		Files.createDirectories(file.getParent());
		Files.writeString(file, ComponentDefinition.write(template, name));
	}

	/**
	 * This project, a back end whose code is packaged, and a front end beside
	 * it.
	 */
	private static Path project(Path base, boolean isCode) throws Exception {
		CloudFormationTemplate app = new CloudFormationTemplate();
		app.addResource("TableApp", "AWS::DynamoDB::Table",
				Map.of("AttributeDefinitions", List.of(Map.of("AttributeName", "id", "AttributeType", "S")),
						"KeySchema", List.of(Map.of("AttributeName", "id", "KeyType", "HASH")), "BillingMode",
						"PAY_PER_REQUEST"));
		if (isCode) {
			app.parameter("CodeBucket", "Bucket the code is uploaded to");
			app.parameter("CodeKeyApp", "Key of the code");
			app.upload(Upload.LAMBDA_CODE, Map.of(Upload.PARAMETER, "CodeKeyApp"));
		}
		definition(base.resolve(ComponentDefinition.FOLDER_LOCATIONS.get(0)), app, "app");
		Files.writeString(base.resolve("target/classes/App.class"), "app");

		CloudFormationTemplate web = new CloudFormationTemplate();
		web.addResource("FilesBucketWeb", "AWS::S3::Bucket", Map.of());
		web.output("FilesBucketWeb", CloudFormationTemplate.ref("FilesBucketWeb"));
		web.upload(Upload.FILES, Map.of(Upload.OUTPUT, "FilesBucketWeb", Upload.EXCLUDE, List.of(".officecloud/")));
		definition(base.resolve("web/dist/.officecloud/component.json"), web, "web");
		Files.writeString(base.resolve("web/dist/index.html"), "<html>Front end</html>");

		Path library = base.resolve("library-1.0.jar");
		Files.writeString(library, "library");
		return library;
	}

	private static DeployMojo mojo(Path base, Path library) {
		DeployMojo mojo = new DeployMojo();
		mojo.baseDirectory = base.toFile();
		mojo.environment = "production";
		mojo.components = List.of(new File("."), new File("web"));
		mojo.application = "goal-test";
		mojo.region = "us-east-1";
		mojo.classpathElements = List.of(base.resolve("target/classes").toString(), library.toString());
		mojo.access = emulatorAccess();
		mojo.environmentVariables = (name) -> null;
		mojo.interactive = false;
		return mojo;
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

			@Override
			public java.util.Optional<java.nio.file.Path> getCertificate() {
				return java.util.Optional.of(net.officefloor.cloud.awsemulator.AwsEmulator.getDirectory(emulator.getPort())
						.resolve(net.officefloor.cloud.awsemulator.AwsEmulator.CA_FILE_NAME));
			}
		};
	}

	@UsesAwsEmulatorTest
	public void pushesAnsweringItsStatus(@TempDir Path base) throws Exception {
		git(base, "init", "-q", "-b", "main");
		Files.writeString(base.resolve("README.md"), "Shop");
		git(base, "add", "README.md");
		git(base, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q", "-m", "First");

		// Nowhere to push until the repository is made
		List<String> infos = new ArrayList<>();
		assertThrows(MojoFailureException.class, () -> push(base, emulatorAccess(), infos).execute());
		assertTrue(answer(infos).startsWith("OFFICEBUILD_PUSH {\"status\":\"gone\""), answer(infos));

		new net.officefloor.build.deployer.Deployer(new net.officefloor.build.deployer.Deployer.Configuration(base,
				"push-goal-test", Region.US_EAST_1, emulatorAccess())).ensureOperations("1.0.0",
						"public.ecr.aws/officefloor/officebuild");
		try {
			infos.clear();
			assertDoesNotThrow(() -> push(base, emulatorAccess(), infos).execute());
			assertEquals("OFFICEBUILD_PUSH {\"status\":\"pushed\"}", answer(infos));

			// Fetched, as where it is kept, with a branch not kept found missing
			infos.clear();
			FetchMojo fetch = new FetchMojo();
			fetch.baseDirectory = base.toFile();
			fetch.application = "push-goal-test";
			fetch.region = "us-east-1";
			fetch.branch = "main";
			fetch.access = emulatorAccess();
			fetch.setLog(new SystemStreamLog() {
				@Override
				public void info(CharSequence content) {
					infos.add(content.toString());
				}
			});
			java.util.function.Supplier<String> fetched = () -> infos.stream()
					.filter((info) -> info.startsWith(FetchMojo.ANSWER_LINE)).reduce((first, last) -> last)
					.orElseThrow();
			assertDoesNotThrow(() -> fetch.execute());
			assertEquals("OFFICEBUILD_FETCH {\"status\":\"fetched\",\"ref\":\"refs/remotes/codecommit/main\"}",
					fetched.get());
			fetch.branch = "missing";
			assertDoesNotThrow(() -> fetch.execute());
			assertTrue(fetched.get().startsWith("OFFICEBUILD_FETCH {\"status\":\"not_found\""), fetched.get());

			// Refused when the repository has what the branch has not
			git(base, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q", "--amend",
					"-m", "Changed");
			infos.clear();
			assertThrows(MojoFailureException.class, () -> push(base, emulatorAccess(), infos).execute());
			assertTrue(answer(infos).startsWith("OFFICEBUILD_PUSH {\"status\":\"rejected\""), answer(infos));

			// Another branch pushed, deleted, and again when no longer there
			git(base, "branch", "release");
			infos.clear();
			PushMojo release = push(base, emulatorAccess(), infos);
			release.branch = "release";
			assertDoesNotThrow(() -> release.execute());
			assertEquals("OFFICEBUILD_PUSH {\"status\":\"pushed\"}", answer(infos));
			for (int i = 0; i < 2; i++) {
				infos.clear();
				PushMojo delete = push(base, emulatorAccess(), infos);
				delete.branch = "release";
				delete.delete = true;
				assertDoesNotThrow(() -> delete.execute());
				assertEquals("OFFICEBUILD_PUSH {\"status\":\"deleted\"}", answer(infos));
			}
			fetch.branch = "release";
			assertDoesNotThrow(() -> fetch.execute());
			assertTrue(fetched.get().startsWith("OFFICEBUILD_FETCH {\"status\":\"not_found\""), fetched.get());
		} finally {
			removeOperations("push-goal-test");
		}
	}

	/**
	 * Removes the operations stack, and the repository, which no stack holds.
	 */
	private static void removeOperations(String application) throws Exception {
		try (software.amazon.awssdk.services.cloudformation.CloudFormationClient cloudFormation = emulator
				.client(software.amazon.awssdk.services.cloudformation.CloudFormationClient.builder())) {
			cloudFormation.deleteStack((request) -> request.stackName(application + "-operations"));
		}
		Thread.sleep(2000);
		try (software.amazon.awssdk.services.codecommit.CodeCommitClient codeCommit = emulator
				.client(software.amazon.awssdk.services.codecommit.CodeCommitClient.builder())) {
			codeCommit.deleteRepository((request) -> request.repositoryName(application));
		}
	}

	@UsesAwsEmulatorTest
	public void operationsAnswersItsStatus(@TempDir Path base) throws Exception {
		List<String> infos = new ArrayList<>();
		OperationsMojo mojo = new OperationsMojo();
		mojo.baseDirectory = base.toFile();
		mojo.application = "operations-goal-test";
		mojo.region = "us-east-1";
		mojo.officebuildVersion = "1.0.0";
		mojo.imageRepository = "000000000000.dkr.ecr.us-east-1.amazonaws.com/officebuild";
		mojo.access = emulatorAccess();
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		java.util.function.Supplier<String> answer = () -> infos.stream()
				.filter((info) -> info.startsWith(OperationsMojo.ANSWER_LINE)).reduce((first, last) -> last)
				.orElseThrow();
		try {
			// Read only, before it is made
			assertDoesNotThrow(() -> mojo.execute());
			assertEquals("OFFICEBUILD_OPERATIONS {\"status\":\"none\",\"run\":\"none\"}", answer.get());

			// Made, then nothing to do
			mojo.setUp = true;
			assertDoesNotThrow(() -> mojo.execute());
			assertTrue(answer.get().startsWith(
					"OFFICEBUILD_OPERATIONS {\"repository\":\"made\",\"set_up\":\"made\",\"status\":\"current\""),
					answer.get());
			assertDoesNotThrow(() -> mojo.execute());
			assertTrue(answer.get().startsWith("OFFICEBUILD_OPERATIONS {\"set_up\":\"unchanged\",\"status\":\"current\""),
					answer.get());
			assertTrue(answer.get().contains("\"narrow_role\":\"arn:aws:iam::000000000000:role/"), answer.get());
			assertTrue(answer.get().contains("\"status\":\"current\",\"version\":1,\"application\":\"operations-goal-test\",\"region\":\"us-east-1\""),
					answer.get());

			// A commit not yet run, then a run started
			mojo.setUp = false;
			mojo.commit = "0123456789abcdef0123456789abcdef01234567";
			assertDoesNotThrow(() -> mojo.execute());
			assertTrue(answer.get().endsWith("\"run\":\"none\"}"), answer.get());
			mojo.commit = null;
			mojo.startRun = true;
			assertDoesNotThrow(() -> mojo.execute());
			assertTrue(answer.get().contains("\"started\":true,\"run\":\""), answer.get());
			assertFalse(answer.get().contains("\"run\":\"none\""), answer.get());

			// A run started naming a commit of the release branch is that commit's
			git(base, "init", "-q", "-b", "release");
			Files.writeString(base.resolve("README.md"), "Shop");
			git(base, "add", "README.md");
			git(base, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q", "-m", "First");
			new net.officefloor.build.deployer.Deployer(new net.officefloor.build.deployer.Deployer.Configuration(base,
					"operations-goal-test", Region.US_EAST_1, emulatorAccess())).push(base, "release");
			mojo.commit = git(base, "rev-parse", "HEAD");
			assertDoesNotThrow(() -> mojo.execute());
			assertTrue(answer.get().contains("\"started\":true,\"run\":\""), answer.get());
			assertFalse(answer.get().contains("\"run\":\"none\""), "Run of the commit named: " + answer.get());
		} finally {
			removeOperations("operations-goal-test");
		}
	}

	@UsesAwsEmulatorTest
	public void investigateAnswersTheRole(@TempDir Path base) throws Exception {
		List<String> infos = new ArrayList<>();
		InvestigateMojo mojo = new InvestigateMojo();
		mojo.baseDirectory = base.toFile();
		mojo.application = "investigate-goal-test";
		mojo.region = "us-east-1";
		mojo.access = emulatorAccess();
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		try {
			assertDoesNotThrow(() -> mojo.execute());
			String answer = infos.stream().filter((info) -> info.startsWith(InvestigateMojo.ANSWER_LINE))
					.reduce((first, last) -> last).orElseThrow();
			assertEquals("OFFICEBUILD_INVESTIGATE {\"status\":\"ready\",\"role\":\"arn:aws:iam::000000000000:role/"
					+ "officebuild-investigate\"}", answer);
		} finally {
			try (IamClient iam = emulator.client(IamClient.builder())) {
				iam.detachRolePolicy((request) -> request.roleName("officebuild-investigate")
						.policyArn("arn:aws:iam::aws:policy/ReadOnlyAccess"));
				iam.deleteRolePolicy((request) -> request.roleName("officebuild-investigate").policyName("no-data"));
				iam.deleteRole((request) -> request.roleName("officebuild-investigate"));
			}
		}
	}

	@UsesAwsEmulatorTest
	public void administratorIsMadeWithThePasswordGiven() throws Exception {
		List<String> infos = new ArrayList<>();
		AdministratorMojo mojo = new AdministratorMojo();
		mojo.access = emulatorAccess();
		mojo.madeBy = "OfficeAssistant";
		mojo.environment = Map.of(AdministratorMojo.USERNAME_VARIABLE, "jsmith",
				AdministratorMojo.PASSWORD_VARIABLE, "a-Secret-of-the-persons-1")::get;
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		try {
			assertDoesNotThrow(() -> mojo.execute());
			assertEquals("OFFICEBUILD_ADMINISTRATOR {\"status\":\"made\",\"account\":\"000000000000\","
					+ "\"signIn\":\"https://000000000000.signin.aws.amazon.com/console\"}", administratorAnswer(infos));
			assertTrue(infos.stream().noneMatch((info) -> info.contains("a-Secret-of-the-persons-1")), "Never logged");
			try (IamClient iam = emulator.client(IamClient.builder())) {
				assertEquals(List.of(Administrator.ADMINISTRATOR_POLICY),
						iam.listAttachedUserPolicies((request) -> request.userName("jsmith")).attachedPolicies()
								.stream().map((policy) -> policy.policyArn()).toList());
				assertEquals("jsmith", iam.getLoginProfile((request) -> request.userName("jsmith")).loginProfile()
						.userName(), "Signs in to the console");
			}

			// Made again, the user is kept as it is
			infos.clear();
			assertDoesNotThrow(() -> mojo.execute());
			assertTrue(administratorAnswer(infos).contains("\"status\":\"exists\""), administratorAnswer(infos));
		} finally {
			try (IamClient iam = emulator.client(IamClient.builder())) {
				iam.detachUserPolicy(
						(request) -> request.userName("jsmith").policyArn(Administrator.ADMINISTRATOR_POLICY));
				iam.deleteLoginProfile((request) -> request.userName("jsmith"));
				iam.deleteUser((request) -> request.userName("jsmith"));
			}
		}
	}

	@UsesAwsEmulatorTest
	public void administratorRefusedAWeakPasswordLeavesNothingMade() throws Exception {
		List<String> infos = new ArrayList<>();
		AdministratorMojo mojo = new AdministratorMojo();
		mojo.access = emulatorAccess();
		mojo.madeBy = "OfficeAssistant";
		mojo.environment = Map.of(AdministratorMojo.USERNAME_VARIABLE, "weak",
				AdministratorMojo.PASSWORD_VARIABLE, "Short-1")::get;
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		try (IamClient iam = emulator.client(IamClient.builder())) {
			iam.updateAccountPasswordPolicy((request) -> request.minimumPasswordLength(20));
			try {
				assertDoesNotThrow(() -> mojo.execute());
				assertTrue(administratorAnswer(infos).contains("\"status\":\"weak_password\""),
						administratorAnswer(infos));
				assertTrue(iam.listUsers().users().stream().noneMatch((user) -> "weak".equals(user.userName())),
						"Nothing made");
			} finally {
				iam.deleteAccountPasswordPolicy();
			}
		}
	}

	@Test
	public void administratorNeedsTheUserNameAndPassword() {
		AdministratorMojo mojo = new AdministratorMojo();
		mojo.environment = Map.of(AdministratorMojo.USERNAME_VARIABLE, "jsmith")::get;
		assertThrows(MojoFailureException.class, () -> mojo.execute());
	}

	@Test
	public void administratorNeedsANameIamAllows() {
		List<String> infos = new ArrayList<>();
		AdministratorMojo mojo = new AdministratorMojo();
		mojo.environment = Map.of(AdministratorMojo.USERNAME_VARIABLE, "j smith", AdministratorMojo.PASSWORD_VARIABLE,
				"a-Secret-of-the-persons-1")::get;
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		assertDoesNotThrow(() -> mojo.execute());
		assertEquals("OFFICEBUILD_ADMINISTRATOR {\"status\":\"invalid_name\"}", administratorAnswer(infos));
	}

	/**
	 * Obtains the last answer of the administrator goal.
	 */
	private static String administratorAnswer(List<String> infos) {
		return infos.stream().filter((info) -> info.startsWith(AdministratorMojo.ANSWER_LINE))
				.reduce((first, last) -> last).orElseThrow();
	}

	@UsesAwsEmulatorTest
	public void reachesTheEmulatorOnItsPort(@TempDir Path base) throws Exception {
		git(base, "init", "-q", "-b", "main");
		Files.writeString(base.resolve("README.md"), "Shop");
		git(base, "add", "README.md");
		git(base, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q", "-m", "First");
		List<String> infos = new ArrayList<>();
		PushMojo mojo = push(base, null, infos);
		mojo.application = "port-goal-test";
		mojo.emulatorPort = emulator.getPort();
		assertThrows(MojoFailureException.class, () -> mojo.execute());
		assertTrue(answer(infos).startsWith("OFFICEBUILD_PUSH {\"status\":\"gone\""), answer(infos));
	}

	@Test
	public void pushNeedsAwsSignIn(@TempDir Path base) throws Exception {
		AwsAccess notConnected = new AwsAccess() {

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
					throw software.amazon.awssdk.core.exception.SdkClientException.create("No session");
				};
			}

			@Override
			public java.util.Optional<java.nio.file.Path> getCertificate() {
				return java.util.Optional.of(net.officefloor.cloud.awsemulator.AwsEmulator.getDirectory(emulator.getPort())
						.resolve(net.officefloor.cloud.awsemulator.AwsEmulator.CA_FILE_NAME));
			}
		};
		List<String> infos = new ArrayList<>();
		assertThrows(MojoFailureException.class, () -> push(base, notConnected, infos).execute());
		assertEquals("OFFICEBUILD_PUSH {\"status\":\"not_connected\",\"message\":\"Not signed in to AWS."
				+ " Connect to AWS, then push again\"}", answer(infos));
	}

	private static PushMojo push(Path base, AwsAccess access, List<String> infos) {
		PushMojo mojo = new PushMojo();
		mojo.baseDirectory = base.toFile();
		mojo.application = "push-goal-test";
		mojo.region = "us-east-1";
		mojo.branch = "main";
		mojo.access = access;
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		return mojo;
	}

	private static String answer(List<String> infos) {
		return infos.stream().filter((info) -> info.startsWith(PushMojo.ANSWER_LINE)).findFirst().orElseThrow();
	}

	private static String git(Path folder, String... arguments) throws Exception {
		List<String> command = new ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes());
		assertEquals(0, process.waitFor(), output);
		return output.strip();
	}

	@Test
	public void packagesThisProjectsCodeAndFindsFrontEndFiles(@TempDir Path base) throws Exception {
		Path library = project(base, true);
		DeployMojo mojo = mojo(base, library);
		Path output = base.resolve("target/officebuild/production");
		Assembly assembled = new Assembly(mojo.components, base, output, new SystemStreamLog());
		Map<String, Path> artifacts = mojo.artifacts(assembled, base, output);

		// Code archive: classes at the top, libraries in lib
		List<String> entries = new ArrayList<>();
		try (ZipFile zip = new ZipFile(artifacts.get("app").toFile())) {
			zip.stream().forEach((entry) -> entries.add(entry.getName()));
		}
		assertTrue(entries.contains("App.class"), entries.toString());
		assertTrue(entries.contains("lib/library-1.0.jar"), entries.toString());

		// Front end's built files
		assertEquals(base.resolve("web/dist"), artifacts.get("web"));
	}

	@Test
	public void codeOfAnotherProjectRefused(@TempDir Path base) throws Exception {
		Path library = project(base, true);
		Path other = base.resolve("other");
		Files.createDirectories(other);
		DeployMojo mojo = mojo(other, library);
		mojo.components = List.of(base.toFile(), base.resolve("web").toFile());
		Assembly assembled = new Assembly(mojo.components, other.toAbsolutePath(), other.resolve("out"),
				new SystemStreamLog());
		MojoFailureException failure = assertThrows(MojoFailureException.class,
				() -> mojo.artifacts(assembled, other.toAbsolutePath(), other.resolve("out")));
		assertTrue(failure.getMessage().contains("its own project"), failure.getMessage());
	}

	/**
	 * Work after deployment, provided only by a module of the application.
	 */
	public static class ApplicationOnlyType implements AfterDeploymentType {

		@Override
		public String getType() {
			return "application-only";
		}

		@Override
		public void run(Map<String, Object> settings, AfterDeploymentContext context) {
		}
	}

	@Test
	public void findsWorkAfterDeploymentInApplicationsModules(@TempDir Path base) throws Exception {
		Path library = project(base, false);
		DeployMojo mojo = mojo(base, library);

		// Registered only in the application's classes, as a module's jar does
		Path services = base.resolve("target/classes/META-INF/services/" + AfterDeploymentType.class.getName());
		Files.createDirectories(services.getParent());
		Files.writeString(services, ApplicationOnlyType.class.getName());

		// Not found by the plugin alone
		assertFalse(ServiceLoader.load(AfterDeploymentType.class, DeployMojo.class.getClassLoader()).stream()
				.anyMatch((type) -> type.type().equals(ApplicationOnlyType.class)));

		// Found with the application's modules
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(mojo.classpathElements)) {
			assertTrue(ServiceLoader.load(AfterDeploymentType.class, modules).stream()
					.anyMatch((type) -> type.get().getType().equals("application-only")));
		}
	}

	@Test
	public void secretsFromEnvironmentVariables() {
		assertEquals("OFFICECLOUD_SECRET_COGNITO_PROVIDER_GOOGLE_CLIENT_SECRET",
				DeployMojo.secretVariable("cognito.provider.google.client_secret"));
	}

	@UsesAwsEmulatorTest
	public void deploysThenDestroys(@TempDir Path base) throws Exception {
		Path library = project(base, false);
		DeployMojo deploy = mojo(base, library);
		try {
			deploy.execute();

			// Deployed, with the front end's files uploaded
			Path output = base.resolve("target/officebuild/production");
			String deployed = Files.readString(output.resolve(DeployMojo.DEPLOYED_FILE));
			assertTrue(deployed.contains("\"Application\":\"goal-test\""), deployed);
			try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
				String bucket = cloudFormation.describeStacks((request) -> request.stackName("goal-test")).stacks()
						.get(0).outputs().stream().filter((output1) -> output1.outputKey().equals("FilesBucketWeb"))
						.findFirst().orElseThrow().outputValue();
				try (S3Client s3 = emulator.client(S3Client.builder().forcePathStyle(true))) {
					assertEquals("text/html; charset=utf-8",
							s3.headObject((request) -> request.bucket(bucket).key("index.html")).contentType());
				}
			}

			// Not confirmed, so only listed, with the warning
			List<String> said = new java.util.ArrayList<>();
			DestroyMojo listing = destroy(base, null);
			listing.setLog(new org.apache.maven.plugin.logging.SystemStreamLog() {
				@Override
				public void info(CharSequence content) {
					said.add(content.toString());
				}

				@Override
				public void warn(CharSequence content) {
					said.add(content.toString());
				}
			});
			listing.execute();
			assertTrue(said.containsAll(DestroyMojo.WARNING), said.toString());
			assertTrue(said.stream().anyMatch((line) -> line.startsWith(DestroyMojo.ANSWER_LINE + "{\"status\":\"confirm_needed\"")),
					said.toString());
			try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
				assertEquals(1, cloudFormation.describeStacks((request) -> request.stackName("goal-test")).stacks().size(),
						"Nothing removed");
			}
		} finally {
			destroy(base, "goal-test").execute();
		}
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			assertFalse(cloudFormation.listStacks().stackSummaries().stream()
					.filter((summary) -> !summary.stackStatusAsString().equals("DELETE_COMPLETE"))
					.anyMatch((summary) -> summary.stackName().startsWith("goal-test")), "Removed");
		}
	}

	private static DestroyMojo destroy(Path base, String confirm) {
		DestroyMojo destroy = new DestroyMojo();
		destroy.baseDirectory = base.toFile();
		destroy.environment = "production";
		destroy.application = "goal-test";
		destroy.region = "us-east-1";
		destroy.confirm = confirm;
		destroy.access = emulatorAccess();
		destroy.waits = (takeDown) -> takeDown.waits(java.time.Duration.ZERO, java.time.Duration.ofMillis(100),
				java.time.Duration.ofMinutes(2));
		return destroy;
	}

}
