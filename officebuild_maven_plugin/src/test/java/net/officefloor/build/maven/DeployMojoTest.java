package net.officefloor.build.maven;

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
import net.officefloor.build.deployer.AwsAccess;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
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
		};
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
		} finally {
			DestroyMojo destroy = new DestroyMojo();
			destroy.baseDirectory = base.toFile();
			destroy.environment = "production";
			destroy.application = "goal-test";
			destroy.region = "us-east-1";
			destroy.access = emulatorAccess();
			destroy.execute();
		}
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			assertFalse(cloudFormation.listStacks().stackSummaries().stream()
					.filter((summary) -> !summary.stackStatusAsString().equals("DELETE_COMPLETE"))
					.anyMatch((summary) -> summary.stackName().startsWith("goal-test")), "Removed");
		}
	}

}
