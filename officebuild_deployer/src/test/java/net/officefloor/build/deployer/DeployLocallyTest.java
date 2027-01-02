package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import net.officefloor.cloud.cloudformation.AfterDeploymentContext;
import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.FrontDoor;
import net.officefloor.cloud.cloudformation.SeedType;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;

/**
 * Tests the {@link Deployer} deploying to AWS Emulator to run the application
 * locally: only what the function uses, then the seed data.
 *
 * @author Daniel Sagenschneider
 */
public class DeployLocallyTest {

	private static final String APPLICATION = "local-test";

	private static final String ORIGIN = "https://localhost:8443";

	@RegisterExtension
	@Order(1)
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	/**
	 * What the seed saw.
	 */
	static final Map<String, String> seen = new ConcurrentHashMap<>();

	/**
	 * Seed recording where it loads from and the table it loads into.
	 */
	public static class RecordSeed implements SeedType {

		@Override
		public String getType() {
			return "local-test";
		}

		@Override
		public void load(Map<String, Object> settings, Path seed, AfterDeploymentContext context) {
			seen.put("seed", seed.toString());
			seen.put("table", context.getSetting((String) settings.get("Setting")));
		}

		@Override
		public void save(Map<String, Object> settings, Path saved, AfterDeploymentContext context) {
			seen.put("saved", saved.toString());
			seen.put("saved table", context.getSetting((String) settings.get("Setting")));
		}

		@Override
		public void restore(Map<String, Object> settings, Path saved, AfterDeploymentContext context) {
			seen.put("restored", saved.toString());
			seen.put("restored table", context.getSetting((String) settings.get("Setting")));
		}
	}

	/**
	 * The application as assembled: a function with its log group, URL and
	 * distribution, a table it uses, and a stack in <code>us-east-1</code>.
	 */
	private static CloudFormationTemplate application() {
		CloudFormationTemplate main = new CloudFormationTemplate();

		// Stack in us-east-1, all hosting
		CloudFormationTemplate first = main.stack("EdgeFirst", CloudFormationTemplate.US_EAST_1);
		first.addResource("Acl", "AWS::SNS::Topic", Map.of()).notRunLocally();
		first.output("AclArn", CloudFormationTemplate.ref("Acl"));
		Object acl = main.input("EdgeFirst", "AclArn");

		// What the function uses
		main.addResource("LogGroupApp", "AWS::Logs::LogGroup",
				Map.of("LogGroupName", CloudFormationTemplate.sub("/aws/lambda/${AWS::StackName}-app")));
		main.addResource("Table", "AWS::DynamoDB::Table",
				Map.of("BillingMode", "PAY_PER_REQUEST", "AttributeDefinitions",
						List.of(Map.of("AttributeName", "pk", "AttributeType", "S")), "KeySchema",
						List.of(Map.of("AttributeName", "pk", "KeyType", "HASH"))));
		main.setting("officecloud.test.table", CloudFormationTemplate.ref("Table"));
		main.seed("local-test", "local-test", Map.of("Setting", "officecloud.test.table"));

		// The hosting
		main.parameter("CodeBucket", "Bucket of the code");
		main.parameter(FrontDoor.ORIGIN_PARAMETER, "Address", FrontDoor.UNKNOWN_ORIGIN);
		Map<String, Object> variables = new LinkedHashMap<>();
		variables.put("FIXED", "fixed-value");
		variables.put("TABLE", CloudFormationTemplate.ref("Table"));
		variables.put("OFFICECLOUD_ORIGIN", CloudFormationTemplate.ref(FrontDoor.ORIGIN_PARAMETER));
		// What CloudFront sends with each request, which nothing sends locally
		main.generatedParameter(FrontDoor.DOOR_KEY_PARAMETER, "Secret of the hosting");
		variables.put("OFFICECLOUD_DOOR_KEY", CloudFormationTemplate.ref(FrontDoor.DOOR_KEY_PARAMETER));
		main.addResource("FunctionApp", "AWS::Lambda::Function",
				Map.of("Handler", "app.Handler::handleRequest", "Code",
						Map.of("S3Bucket", CloudFormationTemplate.ref("CodeBucket")), "LoggingConfig",
						Map.of("LogGroup", CloudFormationTemplate.ref("LogGroupApp")), "Environment",
						Map.of("Variables", variables)))
				.dependsOn("LogGroupApp").notRunLocally();
		main.addResource("UrlApp", "AWS::Lambda::Url",
				Map.of("TargetFunctionArn", CloudFormationTemplate.getAtt("FunctionApp", "Arn"))).notRunLocally();
		main.addResource("FilesBucketWeb", "AWS::S3::Bucket", Map.of()).notRunLocally();
		main.addResource("Distribution", "AWS::CloudFront::Distribution", Map.of("DistributionConfig", Map.of(
				"WebACLId", acl, "Origins",
				List.of(Map.of("Id", "FrontEndWeb", "S3OriginConfig", Map.of(), "DomainName",
						CloudFormationTemplate.getAtt("FilesBucketWeb", "RegionalDomainName")),
						Map.of("Id", "LambdaApp", "CustomOriginConfig", Map.of(), "DomainName",
								CloudFormationTemplate.getAtt("UrlApp", "FunctionUrl"))),
				"DefaultCacheBehavior", Map.of("TargetOriginId", "FrontEndWeb"), "CacheBehaviors",
				List.of(Map.of("PathPattern", "/auth/*", "TargetOriginId", "LambdaApp"),
						Map.of("PathPattern", "/api/*", "TargetOriginId", "LambdaApp")))))
				.notRunLocally();
		main.output(FrontDoor.ADDRESS_OUTPUT, CloudFormationTemplate.getAtt("Distribution", "DomainName"));
		return main;
	}

	private static Deployer deployer(Path directory, CloudFormationTemplate application, List<String> progress)
			throws Exception {
		return deployer(directory, application, progress, (configuration) -> {
		});
	}

	private static Deployer deployer(Path directory, CloudFormationTemplate application, List<String> progress,
			java.util.function.Consumer<Deployer.Configuration> configure) throws Exception {
		Path deployment = directory.resolve("deployment");
		ApplicationAssembly.write(application, List.of("app"), deployment);
		Deployer.Configuration configuration = new Deployer.Configuration(deployment, APPLICATION, Region.US_EAST_1,
				new AwsAccess() {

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
		}).progress(progress::add).timing(Duration.ofMillis(100), Duration.ofMinutes(2));
		configure.accept(configuration);
		return new Deployer(configuration);
	}

	@UsesAwsEmulatorTest
	public void makesUpProvidedSecrets(@TempDir Path directory) throws Exception {
		CloudFormationTemplate application = application();
		application.secretsPath("/officecloud/local-test");
		application.requireSecret("cognito.provider.google.client_secret",
				CloudFormationTemplate.SecretSource.PROVIDED, "Google's client secret",
				CloudFormationTemplate.LocalSecret.TEXT);
		application.requireSecret("cognito.provider.apple.private_key", CloudFormationTemplate.SecretSource.PROVIDED,
				"Apple's key", CloudFormationTemplate.LocalSecret.EC_PRIVATE_KEY);
		List<String> progress = new ArrayList<>();
		Path seed = directory.resolve("seed");
		deployer(directory, application, progress).deployLocally(ORIGIN, seed);
		String secret = parameter("/officecloud/local-test/cognito.provider.google.client_secret");
		assertTrue(secret.startsWith("local-"), "Made up");
		assertTrue(parameter("/officecloud/local-test/cognito.provider.apple.private_key")
				.startsWith("-----BEGIN PRIVATE KEY-----\n"));
		assertTrue(progress.stream().noneMatch((line) -> line.contains(secret)), "Value never told");

		// A new one each run, so nothing is kept between runs
		deployer(directory, application, progress).deployLocally(ORIGIN, seed);
		assertFalse(secret.equals(parameter("/officecloud/local-test/cognito.provider.google.client_secret")));

		// One the component can not make up is still needed
		application.requireSecret("payment.key", CloudFormationTemplate.SecretSource.PROVIDED, "The payment key");
		IllegalStateException missing = assertThrows(IllegalStateException.class,
				() -> deployer(directory, application, progress).deployLocally(ORIGIN, seed));
		assertTrue(missing.getMessage().contains("payment.key"), missing.getMessage());
	}

	private static String parameter(String name) {
		try (software.amazon.awssdk.services.ssm.SsmClient ssm = emulator
				.client(software.amazon.awssdk.services.ssm.SsmClient.builder())) {
			return ssm.getParameter((request) -> request.name(name).withDecryption(true)).parameter().value();
		}
	}

	@UsesAwsEmulatorTest
	public void savesThenRestoresEachPartsData(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Deployer deployer = deployer(directory, application(), progress);
		deployer.deployLocally(ORIGIN, directory.resolve("seed"));
		String table = seen.get("table");
		Path saved = directory.resolve("saved");
		deployer.saveData(saved);
		assertEquals(saved.resolve(Deployer.SAVED_DATA).toString(), seen.get("saved"));
		assertEquals(table, seen.get("saved table"), "Saved from what is deployed");
		assertEquals(new Deployer.Saved(false, true), Deployer.saved(saved));
		deployer.restoreData(saved, (name) -> Optional.empty());
		assertEquals(saved.resolve(Deployer.SAVED_DATA).toString(), seen.get("restored"));
		assertEquals(table, seen.get("restored table"), "Restored into what is deployed");
	}

	@UsesAwsEmulatorTest
	public void deploysOnlyWhatTheFunctionUses(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Path seed = directory.resolve("seed");
		Deployer.LocalResult result = deployer(directory, application(), progress).deployLocally(ORIGIN, seed);

		// The function, given what the stack gives it on Lambda
		Deployer.LocalResult.Function function = result.getFunction();
		assertEquals("app.Handler::handleRequest", function.getHandler());
		assertEquals("fixed-value", function.getEnvironment().get("FIXED"));
		assertEquals(ORIGIN, function.getEnvironment().get("OFFICECLOUD_ORIGIN"));
		assertFalse(function.getEnvironment().containsKey("OFFICECLOUD_DOOR_KEY"), "Or it would refuse every request");
		assertEquals("/aws/lambda/local-test-app", function.getLogGroup());
		assertTrue(result.isFrontEnd());
		assertEquals(List.of("/auth/", "/api/"), result.getFunctionPaths());

		// Only what the function uses, and none of us-east-1
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			List<String> types = new ArrayList<>();
			cloudFormation.listStackResources((request) -> request.stackName(APPLICATION)).stackResourceSummaries()
					.forEach((resource) -> types.add(resource.resourceType()));
			assertEquals(List.of("AWS::Logs::LogGroup", "AWS::DynamoDB::Table"), types);
			assertFalse(cloudFormation.listStacks().stackSummaries().stream()
					.anyMatch((stack) -> stack.stackName().equals(Deployer.stackName(APPLICATION, "EdgeFirst"))), "Hosting stack left out");
		}
		String table = function.getEnvironment().get("TABLE");
		assertTrue(table.startsWith(APPLICATION), table);

		// Seed data loaded into what was deployed
		assertEquals(seed.toString(), seen.get("seed"));
		assertEquals(table, seen.get("table"));
		assertTrue(progress.contains("Leaving out EdgeFirst, as it is all hosting"), progress.toString());
	}

	@UsesAwsEmulatorTest
	public void servesAsDeployedAtItsAddress(@TempDir Path directory) throws Exception {
		String live = "http://localhost:18080";
		List<String> progress = new ArrayList<>();
		Path code = directory.resolve("app.zip");
		Files.write(code, new byte[] { 'P', 'K', 3, 4, 1, 2, 3 });
		Deployer deployer = deployer(directory, application(), progress,
				(configuration) -> configuration.artifact("app", code).emulatorAddress(live + "/"));
		try {

			// Deployed for the address it is served at, which is its own
			Deployer.Result result = deployer.deploy();
			assertEquals(Optional.of(live), result.getAddress());
			assertEquals(live, deployer.deployed(false).address());

			// Served as deployed: nothing deployed again, and no seed data
			seen.clear();
			Path seed = directory.resolve("seed");
			Deployer.LocalResult served = deployer.serveDeployed(seed);
			assertEquals("app.Handler::handleRequest", served.getFunction().getHandler());
			assertEquals(live, served.getFunction().getEnvironment().get("OFFICECLOUD_ORIGIN"));
			assertTrue(served.getFunction().getEnvironment().get("TABLE").startsWith(APPLICATION));
			assertTrue(seen.isEmpty(), "No seed data loaded: " + seen);
			assertTrue(progress.contains("Serving " + APPLICATION + " as deployed, at " + live), progress.toString());
		} finally {
			deployer.destroy();
		}

		// Never once removed
		IllegalStateException notDeployed = assertThrows(IllegalStateException.class,
				() -> deployer.serveDeployed(directory.resolve("seed")));
		assertEquals(APPLICATION + " is not deployed. Deploy it first", notDeployed.getMessage());
	}

	@UsesAwsEmulatorTest
	public void carriesOnFromAChangeSetNeverRun(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Deployer deployer = deployer(directory, application(), progress);
		deployer.destroy();

		// A run stopped once its change set was made, before running it, leaves
		// the stack in review, which never changes by itself
		leftInReview();

		// Removed at once, never waited for
		long started = System.currentTimeMillis();
		deployer.destroy();
		assertTrue(System.currentTimeMillis() - started < 60_000, "Not waited for");

		// Nor waited for when deployed over
		leftInReview();
		started = System.currentTimeMillis();
		Deployer.LocalResult result = deployer.deployLocally(ORIGIN, directory.resolve("seed"));
		assertTrue(System.currentTimeMillis() - started < 60_000, "Not waited for");
		assertTrue(result.getFunction().getEnvironment().get("TABLE").startsWith(APPLICATION));
		assertTrue(progress.contains("Removing " + APPLICATION + ", which failed to be created"), progress.toString());
	}

	/**
	 * Makes the application's change set without running it, as a run stopped
	 * part way leaves it.
	 */
	private static void leftInReview() {
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			cloudFormation.createChangeSet((request) -> request.stackName(APPLICATION).changeSetName("stopped")
					.changeSetType(ChangeSetType.CREATE)
					.templateBody("{\"Resources\":{\"Topic\":{\"Type\":\"AWS::SNS::Topic\"}}}"));
			assertEquals("REVIEW_IN_PROGRESS", cloudFormation.describeStacks((request) -> request.stackName(APPLICATION))
					.stacks().get(0).stackStatusAsString());
		}
	}

	@UsesAwsEmulatorTest
	public void refusesWhatNeedsTheHosting(@TempDir Path directory) throws Exception {
		CloudFormationTemplate application = application();
		application.addResource("Alarm", "AWS::SNS::Topic",
				Map.of("TopicName", CloudFormationTemplate.getAtt("FunctionApp", "Arn")));
		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> deployer(directory, application, new ArrayList<>()).deployLocally(ORIGIN, directory));
		assertEquals("In stack Main, Alarm needs FunctionApp, which is left out when run locally",
				failure.getMessage());
	}

	@Test
	public void onlyToTheEmulator(@TempDir Path directory) throws Exception {
		Path deployment = directory.resolve("deployment");
		ApplicationAssembly.write(application(), List.of("app"), deployment);
		Deployer deployer = new Deployer(new Deployer.Configuration(deployment, APPLICATION, Region.US_EAST_1,
				AwsAccess.aws(software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider.create())));
		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> deployer.deployLocally(ORIGIN, directory));
		assertEquals("Running locally deploys only to AWS Emulator", failure.getMessage());
	}

	@Test
	public void stackWithoutHosting() {
		LocalStack local = new LocalStack("Main",
				"{\"Resources\":{\"Topic\":{\"Type\":\"AWS::SNS::Topic\"}},\"Outputs\":{}}", List.of());
		assertTrue(local.functions.isEmpty());
		assertFalse(local.isFrontEnd);
		assertTrue(local.templateBody.contains("Topic"), "Kept whole");
		assertNull(new LocalStack("EdgeFirst", "{\"Resources\":{\"Topic\":{\"Type\":\"AWS::SNS::Topic\"}}}",
				List.of("Topic")).templateBody, "All hosting, so not deployed");
	}

}
