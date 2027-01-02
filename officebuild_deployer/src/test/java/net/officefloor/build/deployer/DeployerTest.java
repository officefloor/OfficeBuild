package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import net.officefloor.cloud.cloudformation.AdministratorWay;
import net.officefloor.cloud.cloudformation.AfterDeploymentContext;
import net.officefloor.cloud.cloudformation.AfterDeploymentAsk;
import net.officefloor.cloud.cloudformation.AfterDeploymentType;
import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.FrontDoor;
import net.officefloor.cloud.cloudformation.SessionLookupType;
import net.officefloor.cloud.cloudformation.Upload;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tests the {@link Deployer} against AWS Emulator: stacks through change sets,
 * inputs between stacks, uploaded code and files, the application's address,
 * secrets, work after deployment, and removing everything.
 *
 * @author Daniel Sagenschneider
 */
public class DeployerTest {

	private static final String APPLICATION = "deployer-test";

	private static final String SECRETS_PATH = "/officecloud-deployer-test/deployer-test/";

	/**
	 * Where another application of the account keeps its secrets.
	 */
	private static final String POOL_SETTING = "officecloud.test.pool";

	private static final String OTHER_SECRETS_PATH = "/officecloud-deployer-test/another/";

	private static final String ADDRESS = "https://check.example.test";

	private static final String ANSWER = "a-long-enough-answer";

	@RegisterExtension
	@Order(1)
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	/**
	 * What the work after deployment saw.
	 */
	static final Map<String, String> seen = new ConcurrentHashMap<>();

	/**
	 * Work after deployment, reading settings and secrets, and writing one.
	 */
	public static class RecordWork implements AfterDeploymentType {

		@Override
		public String getType() {
			return "deployer-test";
		}

		@Override
		public List<AfterDeploymentAsk> getAsks(Map<String, Object> settings, AfterDeploymentContext deployed) {
			if ("again".equals(settings.get("Mode"))) {
				return List.of(new AfterDeploymentAsk("test.again", "Again", false, null, null));
			}
			if ("fields".equals(settings.get("Mode"))) {
				return List.of(new AfterDeploymentAsk("test.username", "User name", false, null,
						(answer) -> answer.contains(" ") ? "No spaces" : null),
						new AfterDeploymentAsk("test.secret", "Password", true, null, null));
			}
			if ("signed-in".equals(settings.get("Mode"))) {
				return List.of();
			}
			if ("pool".equals(settings.get("Mode"))) {
				// As the user pool's, asking only while it is not deployed
				if (deployed != null) {
					deployed.getSetting(POOL_SETTING);
					return List.of();
				}
				return List.of(new AfterDeploymentAsk("test.pool", "First user", false, "first", null));
			}
			return ((deployed != null) || "before".equals(settings.get("Mode"))) ? List.of()
					: List.of(new AfterDeploymentAsk("test.password", "Test password", true, null,
							(answer) -> (answer.length() < 12) ? "Use at least 12 characters" : null));
		}

		@Override
		public Boolean isAdministratorNeeded(Map<String, Object> settings, AfterDeploymentContext deployed) {
			// The users kept by the work after, with none of the others
			return (settings.get("Mode") != null) ? null
					: !(seen.containsKey("administrator") || seen.containsKey("signedIn"));
		}

		@Override
		public boolean isBeforeStacks(Map<String, Object> settings, AfterDeploymentContext deployed) {
			if ("pool".equals(settings.get("Mode")) && (deployed != null)) {
				deployed.getSetting(POOL_SETTING); // as reading what is deployed
			}
			return "before".equals(settings.get("Mode"));
		}

		@Override
		public void run(Map<String, Object> settings, AfterDeploymentContext context) {
			if ("before".equals(settings.get("Mode"))) {
				seen.put("before", context.getSetting((String) settings.get("Setting")));
				return;
			}
			if ("again".equals(settings.get("Mode"))) {
				seen.put("again", context.getAnswer("test.again").orElse("none"));
				return;
			}
			if ("fields".equals(settings.get("Mode"))) {
				seen.put("administrator", context.getAnswer("test.username").orElse("none"));
				return;
			}
			if ("pool".equals(settings.get("Mode"))) {
				seen.put("pool", context.getAnswer("test.pool").orElse("none"));
				return;
			}
			if ("signed-in".equals(settings.get("Mode"))) {
				seen.put("signedIn", context.getAnswer(AdministratorWay.SIGNED_IN_ANSWER).orElse("none"));
				return;
			}
			seen.put("answer", context.getAnswer("test.password").orElse("none"));
			seen.put("bucket", context.getSetting((String) settings.get("Setting")));
			seen.put("origin", context.getSetting(FrontDoor.ORIGIN_SETTING));
			seen.put("provided", context.readSecret("provided"));
			context.writeSecret("after", "written-after");
		}
	}

	/**
	 * Sessions of the live application, finding one person signed in.
	 */
	public static class RecordSessions implements SessionLookupType {

		@Override
		public String getType() {
			return "deployer-sessions";
		}

		@Override
		public Sessions open(Map<String, Object> settings, AfterDeploymentContext context) {
			String table = (String) settings.get("Table");
			return (cookies) -> "live-session".equals(cookies.get("session"))
					? Optional.of(new SignedIn("google_person@" + table, List.of()))
					: Optional.empty();
		}
	}

	/**
	 * Writes the deployment, as the key command does: a stack in
	 * <code>us-east-1</code> giving an output to the application's own.
	 */
	private static Path deployment(Path directory) throws Exception {
		return deployment(directory, false);
	}

	/**
	 * Writes the deployment, with a resource the component keeps, as the user
	 * pool is, when <code>isKept</code>.
	 */
	private static Path deployment(Path directory, boolean isKept) throws Exception {
		CloudFormationTemplate main = new CloudFormationTemplate();

		// Stack before, giving an output
		CloudFormationTemplate first = main.stack("EdgeFirst", CloudFormationTemplate.US_EAST_1);
		first.addResource("Topic", "AWS::SNS::Topic", Map.of());
		first.output("TopicArn", CloudFormationTemplate.ref("Topic"));
		main.output("SeenTopic", main.input("EdgeFirst", "TopicArn"));

		// Code, given by the deployer
		main.setComponent("app");
		main.parameter("CodeBucket", "Bucket the code is uploaded to");
		main.parameter("CodeKeyApp", "Key of the code");
		main.upload(Upload.LAMBDA_CODE, Map.of(Upload.PARAMETER, "CodeKeyApp"));
		main.output("SeenCode", CloudFormationTemplate.ref("CodeKeyApp"));

		// The application's address, given back once known
		main.parameter(FrontDoor.ORIGIN_PARAMETER, "Address", FrontDoor.UNKNOWN_ORIGIN);
		main.addResource("Files", "AWS::S3::Bucket", Map.of("Tags",
				List.of(Map.of("Key", "origin", "Value", CloudFormationTemplate.ref(FrontDoor.ORIGIN_PARAMETER)))));
		main.output(FrontDoor.ADDRESS_OUTPUT, ADDRESS);
		main.output("SeenOrigin", CloudFormationTemplate.ref(FrontDoor.ORIGIN_PARAMETER));
		main.setting("officecloud.test.bucket", CloudFormationTemplate.ref("Files"));

		// A role, as a function's
		main.addResource("Role", "AWS::IAM::Role", Map.of("AssumeRolePolicyDocument",
				Map.of("Version", "2012-10-17", "Statement", List.of(Map.of("Effect", "Allow", "Principal",
						Map.of("Service", "lambda.amazonaws.com"), "Action", "sts:AssumeRole")))));
		main.output("RoleName", CloudFormationTemplate.ref("Role"));
		if (isKept) {
			main.addResource("People", "AWS::S3::Bucket", Map.of()).kept();
		}

		// Secrets, and work after deployment
		main.secretsPath("/officecloud-deployer-test/" + CloudFormationTemplate.APPLICATION_TOKEN + "/");
		main.requireSecret("generated", CloudFormationTemplate.SecretSource.GENERATED_KEY, "Key");
		main.requireSecret("provided", CloudFormationTemplate.SecretSource.PROVIDED, "Given by the person");
		main.requireSecret("after", CloudFormationTemplate.SecretSource.AFTER_DEPLOYMENT, "Written after");
		main.afterDeployment("test:after", "deployer-test", Map.of("Setting", "officecloud.test.bucket"));
		main.afterDeployment("test:before", "deployer-test",
				Map.of("Mode", "before", "Setting", "officecloud.test.bucket"));

		// Ways an administrator is made, and the sessions finding who signed in
		main.administratorWay("password", "User name and password", null, "deployer-test", Map.of("Mode", "fields"));
		main.administratorWay("google", "Google", "/auth/login/google", "deployer-test", Map.of("Mode", "signed-in"));
		main.sessionLookup("sessions", "deployer-sessions", Map.of("Table", "sessions"));

		// Front end files
		main.setComponent("web");
		main.addResource("WebBucket", "AWS::S3::Bucket", Map.of());
		main.output("WebBucket", CloudFormationTemplate.ref("WebBucket"));
		main.upload(Upload.FILES, Map.of(Upload.OUTPUT, "WebBucket", Upload.EXCLUDE, List.of(".officecloud/")));
		main.setComponent(null);

		Path written = directory.resolve("deployment");
		ApplicationAssembly.write(main, List.of("app", "web"), written);
		return written;
	}

	/**
	 * Obtains the last line telling of a stack's parts.
	 */
	private static int lastStackLine(List<String> progress) {
		for (int i = progress.size() - 1; i >= 0; i--) {
			if (progress.get(i).matches("Made \\d+ of \\d+ parts of .*")) {
				return i;
			}
		}
		return -1;
	}

	private static Deployer.Configuration configuration(Path directory, List<String> progress) throws Exception {
		return configuration(directory, progress, false);
	}

	private static Deployer.Configuration configuration(Path directory, List<String> progress, boolean isKept)
			throws Exception {
		return configuration(directory, progress, isKept, APPLICATION);
	}

	private static Deployer.Configuration configuration(Path directory, List<String> progress, boolean isKept,
			String application) throws Exception {
		Path code = directory.resolve("app.zip");
		Files.write(code, new byte[] { 'P', 'K', 3, 4, 1, 2, 3 });
		Path web = directory.resolve("web");
		Files.createDirectories(web.resolve("assets"));
		Files.createDirectories(web.resolve(".officecloud"));
		Files.writeString(web.resolve("index.html"), "<html>Front end</html>");
		Files.writeString(web.resolve("assets/app-a1b2.js"), "console.log('app');");
		Files.writeString(web.resolve(".officecloud/component.json"), "{}");
		return new Deployer.Configuration(deployment(directory, isKept), application, Region.US_EAST_1, emulatorAccess())
				.artifact("app", code).artifact("web", web)
				.providedSecrets((name) -> "provided".equals(name) ? Optional.of("provided-value") : Optional.empty())
				.answers((ask) -> switch (ask.getName()) {
				case "test.password" -> Optional.of(ANSWER);
				case "test.again" -> Optional.of("again-answer");
				default -> Optional.empty();
				}).progress(progress::add).timing(Duration.ofMillis(100), Duration.ofMinutes(2));
	}

	private static AwsAccess emulatorAccess() {
		return emulatorAccess(emulator);
	}

	/**
	 * Reaches AWS Emulator, as the deployer does.
	 */
	static AwsAccess emulatorAccess(AwsEmulatorExtension emulator) {
		return new AwsAccess() {

			@Override
			public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder,
					Region region) {
				return emulator.configure(builder); // one Region in the emulator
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

	/**
	 * An application with no stack in <code>us-east-1</code> has its parts there
	 * made without one, each giving and taking outputs as the stacks would.
	 */
	@UsesAwsEmulatorTest
	public void edgeWithoutStacks(@TempDir Path directory) throws Exception {
		CloudFormationTemplate main = new CloudFormationTemplate();
		CloudFormationTemplate first = main.stack(FrontDoor.EDGE_FIRST_STACK, CloudFormationTemplate.US_EAST_1);
		first.addResource(FrontDoor.WEB_ACL, "AWS::WAFv2::WebACL",
				Map.of("Name", CloudFormationTemplate.sub("${AWS::StackName}"), "Scope", "CLOUDFRONT", "DefaultAction",
						Map.of("Allow", Map.of()), "VisibilityConfig", Map.of("SampledRequestsEnabled", true,
								"CloudWatchMetricsEnabled", true, "MetricName", "WebAcl"),
						"Rules", List.of()));
		first.output(FrontDoor.WEB_ACL_ARN_OUTPUT, CloudFormationTemplate.getAtt(FrontDoor.WEB_ACL, "Arn"));
		main.addResource("Topic", "AWS::SNS::Topic", Map.of());
		main.output("SeenFirewall", main.input(FrontDoor.EDGE_FIRST_STACK, FrontDoor.WEB_ACL_ARN_OUTPUT));
		main.output(FrontDoor.DISTRIBUTION_ID_OUTPUT, "E123");
		CloudFormationTemplate last = main.stack(FrontDoor.EDGE_LAST_STACK, CloudFormationTemplate.US_EAST_1);
		last.addResource(FrontDoor.PLAN, "AWS::PricingPlanManager::Subscription", Map.of("PlanFamily", "CloudFront",
				"PlanTier", "FREE", "ResourceArns",
				List.of(last.input(CloudFormationTemplate.MAIN_STACK, FrontDoor.DISTRIBUTION_ID_OUTPUT),
						last.input(FrontDoor.EDGE_FIRST_STACK, FrontDoor.WEB_ACL_ARN_OUTPUT))));
		Path written = directory.resolve("deployment");
		ApplicationAssembly.write(main, List.of(), written);

		FakeEdge aws = new FakeEdge();
		Deployer deployer = new Deployer(new Deployer.Configuration(written, "edge-test", Region.US_EAST_1,
				emulatorAccess()).edgeParts(aws.parts()).timing(Duration.ofMillis(100), Duration.ofMinutes(2)));
		try {
			Deployer.Result result = deployer.deploy();
			assertEquals(Map.of("Main", "edge-test"), result.getStackNames(), "No other stack");
			String arn = aws.firewalls.get("edge-test-edgefirst").arn();
			assertEquals(arn, result.getOutputs().get("Main").get("SeenFirewall"));
			assertEquals(List.of("E123", arn), aws.plans.get(0).resourceArns());
		} finally {
			deployer.destroy();
		}
		assertEquals(List.of("create firewall", "create plan FREE", "cancel plan", "delete firewall"), aws.changes);
	}

	@UsesAwsEmulatorTest
	public void deploysThenRemovesEverything(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Deployer deployer = new Deployer(configuration(directory, progress));
		try {
			Deployer.Result result = deployer.deploy();
			assertTrue(result.getUnanswered().isEmpty(), "All answered");

			// Stacks, the one before giving its output to the application's
			assertEquals(Map.of("EdgeFirst", "deployer-test-edgefirst", "Main", "deployer-test"),
					result.getStackNames());
			Map<String, String> outputs = result.getOutputs().get("Main");
			assertEquals(result.getOutputs().get("EdgeFirst").get("TopicArn"), outputs.get("SeenTopic"));

			// Code uploaded, named by its content, and given to the stack
			assertTrue(outputs.get("SeenCode").matches("code/app/[0-9a-f]{64}\\.zip"), outputs.get("SeenCode"));

			// Each stack's parts told as they are made, ending with all of them
			for (String stack : List.of("deployer-test-edgefirst", "deployer-test")) {
				List<String> made = progress.stream().filter((line) -> line.endsWith(" parts of " + stack)).toList();
				assertFalse(made.isEmpty(), "Parts of " + stack + " told: " + progress);
				String last = made.get(made.size() - 1);
				java.util.regex.Matcher counts = java.util.regex.Pattern.compile("Made (\\d+) of (\\d+) parts of .*")
						.matcher(last);
				assertTrue(counts.matches(), last);
				assertEquals(counts.group(2), counts.group(1), "All made: " + last);
			}

			// Address given back once known
			assertEquals(Optional.of(ADDRESS), result.getAddress());
			assertEquals(ADDRESS, outputs.get("SeenOrigin"), "Stack updated with its address");

			// Secrets: made, provided, and written after
			try (SsmClient ssm = emulator.client(SsmClient.builder())) {
				String generated = ssm
						.getParameter((request) -> request.name(SECRETS_PATH + "generated").withDecryption(true))
						.parameter().value();
				assertEquals(44, generated.length(), "32 random bytes");
				assertEquals("written-after",
						ssm.getParameter((request) -> request.name(SECRETS_PATH + "after").withDecryption(true))
								.parameter().value());
			}
			assertEquals(ADDRESS, seen.get("origin"));
			assertEquals("provided-value", seen.get("provided"));
			assertTrue(seen.get("bucket").contains("files"), seen.get("bucket"));

			// Work before the stacks runs after them on the first deploy, which makes
			// what it works on
			assertEquals(seen.get("bucket"), seen.get("before"));
			assertTrue(progress.indexOf("Running test:before") > lastStackLine(progress), progress.toString());
			assertFalse(progress.contains("Running test:before before the stacks"), progress.toString());

			// Asked before deploying, answered in memory only
			assertEquals(ANSWER, seen.get("answer"));
			assertFalse(String.join("\n", progress).contains(ANSWER), "Never logged");

			// Run again on the deployed application, such as adding a user
			deployer.run("deployer-test", Map.of("Mode", "again"));
			assertEquals("again-answer", seen.get("again"));

			// The ways an administrator is made, as the parts declared them
			List<Deployer.AdministratorWay> ways = deployer.administratorWays();
			assertEquals(List.of(
					new Deployer.AdministratorWay("password", "User name and password", null,
							List.of(new Deployer.AdministratorField("test.username", "User name", false),
									new Deployer.AdministratorField("test.secret", "Password", true))),
					new Deployer.AdministratorWay("google", "Google", ADDRESS + "/auth/login/google", List.of())),
					ways);

			// Needed, as it signs people in and has no administrator, only read when asked
			assertEquals(Boolean.TRUE, deployer.deployed(true).isAdministratorNeeded());
			assertEquals(null, deployer.deployed(false).isAdministratorNeeded());

			// Made from what was typed, checked first
			IllegalArgumentException poor = assertThrows(IllegalArgumentException.class, () -> deployer
					.addAdministrator("password", Map.of("test.username", "has space", "test.secret", "x"), Map.of()));
			assertEquals("User name: No spaces", poor.getMessage());
			assertEquals("User name: Nothing was typed",
					assertThrows(IllegalArgumentException.class,
							() -> deployer.addAdministrator("password", Map.of("test.secret", "x"), Map.of()))
							.getMessage());
			assertEquals(Deployer.AdministratorMade.added, deployer.addAdministrator("password",
					Map.of("test.username", "keeper", "test.secret", "typed-secret"), Map.of()));
			assertEquals("keeper", seen.get("administrator"));
			assertEquals(Boolean.FALSE, deployer.deployed(true).isAdministratorNeeded(), "No longer needed");
			assertFalse(String.join("\n", progress).contains("typed-secret"), "Never logged");

			// Made from who signed in, found by their session
			assertEquals(Deployer.AdministratorMade.not_signed_in,
					deployer.addAdministrator("google", Map.of(), Map.of("session", "other")));
			assertEquals(null, seen.get("signedIn"), "Nothing made");
			assertEquals(Deployer.AdministratorMade.added,
					deployer.addAdministrator("google", Map.of(), Map.of("session", "live-session")));
			assertEquals("google_person@sessions", seen.get("signedIn"));
			assertFalse(String.join("\n", progress).contains("live-session"), "Never logged");
			assertEquals(Deployer.AdministratorMade.no_such_way, deployer.addAdministrator("apple", Map.of(), Map.of()));

			// Front end files, without the definition, cached by name
			try (S3Client s3 = emulator.client(S3Client.builder().forcePathStyle(true))) {
				String bucket = outputs.get("WebBucket");
				HeadObjectResponse page = s3.headObject((request) -> request.bucket(bucket).key("index.html"));
				assertEquals("text/html; charset=utf-8", page.contentType());
				assertEquals("no-cache", page.cacheControl());
				HeadObjectResponse script = s3
						.headObject((request) -> request.bucket(bucket).key("assets/app-a1b2.js"));
				assertEquals("public, max-age=31536000, immutable", script.cacheControl());
				assertThrows(NoSuchKeyException.class,
						() -> s3.headObject((request) -> request.bucket(bucket).key(".officecloud/component.json")));
			}

			// A secret of a plug in since removed, and another application's
			try (SsmClient ssm = emulator.client(SsmClient.builder())) {
				for (String name : List.of(SECRETS_PATH + "removed.secret", OTHER_SECRETS_PATH + "removed.secret")) {
					ssm.putParameter((request) -> request.name(name)
							.type(software.amazon.awssdk.services.ssm.model.ParameterType.SECURE_STRING).value("old")
							.overwrite(true));
				}
			}

			// Again, unchanged
			progress.clear();
			deployer.deploy();

			// Only its own secret no longer used is removed
			assertTrue(progress.contains("Removed secret removed.secret, no longer used"), progress.toString());
			try (SsmClient ssm = emulator.client(SsmClient.builder())) {
				assertThrows(ParameterNotFoundException.class,
						() -> ssm.getParameter((request) -> request.name(SECRETS_PATH + "removed.secret")));
				assertEquals("old", ssm.getParameter((request) -> request.name(OTHER_SECRETS_PATH + "removed.secret")
						.withDecryption(true)).parameter().value(), "Another application's kept");
				for (String name : new String[] { "generated", "provided", "after" }) {
					ssm.getParameter((request) -> request.name(SECRETS_PATH + name)); // still used, so kept
				}
			}
			assertTrue(progress.contains("deployer-test is unchanged"), progress.toString());
			assertTrue(progress.contains("Code of app already uploaded"), progress.toString());
			assertEquals("none", seen.get("answer"), "Already deployed, so not asked");

			// Once deployed, work before the stacks runs before them, and only then
			int before = progress.indexOf("Running test:before before the stacks");
			assertTrue(before >= 0, progress.toString());
			assertTrue(before < progress.indexOf("deployer-test is unchanged"), progress.toString());
			assertFalse(progress.contains("Running test:before"), "Not again after: " + progress);
			assertTrue(progress.contains("Running test:after"), progress.toString());

		} finally {
			deployer.destroy();
		}

		// Nothing left
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			Set<String> stacks = new java.util.HashSet<>();
			cloudFormation.listStacks().stackSummaries().stream()
					.filter((summary) -> !summary.stackStatusAsString().equals("DELETE_COMPLETE"))
					.forEach((summary) -> stacks.add(summary.stackName()));
			for (String name : new String[] { "deployer-test", "deployer-test-edgefirst", "deployer-test-code" }) {
				assertFalse(stacks.contains(name), name + " removed");
			}
		}
		try (SsmClient ssm = emulator.client(SsmClient.builder())) {
			for (String name : new String[] { "generated", "provided", "after" }) {
				assertThrows(ParameterNotFoundException.class,
						() -> ssm.getParameter((request) -> request.name(SECRETS_PATH + name)), name);
			}

			// Another application's left
			assertEquals("old", ssm.getParameter((request) -> request.name(OTHER_SECRETS_PATH + "removed.secret")
					.withDecryption(true)).parameter().value(), "Another application's kept");
			ssm.deleteParameter((request) -> request.name(OTHER_SECRETS_PATH + "removed.secret"));
		}
	}

	@UsesAwsEmulatorTest
	public void keepsWhatIsKeptOnceTakenAway(@TempDir Path directory) throws Exception {
		Deployer deployer = new Deployer(configuration(directory, new ArrayList<>(), true));
		String kept;
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			try {
				deployer.deploy();
				kept = cloudFormation.describeStackResource(
						(request) -> request.stackName(APPLICATION).logicalResourceId("People"))
						.stackResourceDetail().physicalResourceId();

				// Its component taken away, so carried forward as it was deployed
				Path later = Files.createDirectories(directory.resolve("later"));
				List<String> progress = new ArrayList<>();
				new Deployer(configuration(later, progress, false)).deploy();
				assertTrue(progress.contains("Keeping People of " + APPLICATION
						+ ", which is kept until the application is removed"), String.valueOf(progress));
				assertEquals(kept,
						cloudFormation.describeStackResource(
								(request) -> request.stackName(APPLICATION).logicalResourceId("People"))
								.stackResourceDetail().physicalResourceId(),
						"The same, never made again");
				assertTrue(cloudFormation.getTemplate((request) -> request.stackName(APPLICATION)).templateBody()
						.contains(CloudFormationTemplate.KEPT_METADATA), "Still kept");

				// Added again, found as it was
				progress.clear();
				new Deployer(configuration(Files.createDirectories(directory.resolve("again")), progress, true)).deploy();
				assertFalse(progress.stream().anyMatch((line) -> line.startsWith("Keeping ")), String.valueOf(progress));
				assertEquals(kept,
						cloudFormation.describeStackResource(
								(request) -> request.stackName(APPLICATION).logicalResourceId("People"))
								.stackResourceDetail().physicalResourceId());
			} finally {
				deployer.destroy();
			}
		}

		// Only removing the application deletes it
		try (S3Client s3 = emulator.client(S3Client.builder())) {
			assertFalse(s3.listBuckets().buckets().stream().anyMatch((bucket) -> bucket.name().equals(kept)),
					"Deleted with the application");
		}
	}

	/**
	 * Writes a small deployment, using secrets as the secrets module does when
	 * <code>isSecrets</code>, else with no component using them.
	 */
	private static Deployer secretsDeployer(Path directory, boolean isSecrets, List<String> progress) throws Exception {
		CloudFormationTemplate main = new CloudFormationTemplate();
		main.addResource("Topic", "AWS::SNS::Topic", Map.of());
		if (isSecrets) {
			String path = "/officecloud-deployer-test/" + CloudFormationTemplate.APPLICATION_TOKEN + "/";
			main.secretsPath(path);
			main.setting(CloudFormationTemplate.SECRETS_PATH_SETTING,
					CloudFormationTemplate.sub(CloudFormationTemplate.secretsPath(path, "${AWS::StackName}")));
			main.requireSecret("generated", CloudFormationTemplate.SecretSource.GENERATED_KEY, "Key");
		}
		Path written = Files.createDirectories(directory.resolve(isSecrets ? "secrets" : "none")).resolve("deployment");
		ApplicationAssembly.write(main, List.of(), written);
		return new Deployer(new Deployer.Configuration(written, APPLICATION, Region.US_EAST_1, emulatorAccess())
				.progress(progress::add).timing(Duration.ofMillis(100), Duration.ofMinutes(2)));
	}

	@UsesAwsEmulatorTest
	public void removesTheSecretsOnceNoneAreUsed(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Deployer using = secretsDeployer(directory, true, progress);
		Deployer none = secretsDeployer(directory, false, progress);
		try (SsmClient ssm = emulator.client(SsmClient.builder())) {
			try {
				using.deploy();
				ssm.getParameter((request) -> request.name(SECRETS_PATH + "generated")); // made
				ssm.putParameter((request) -> request.name(OTHER_SECRETS_PATH + "removed.secret")
						.type(software.amazon.awssdk.services.ssm.model.ParameterType.SECURE_STRING).value("old")
						.overwrite(true));

				// Signing in taken away takes the secrets module with it, so the
				// manifest no longer names the path, though its secrets go
				progress.clear();
				none.deploy();
				assertTrue(progress.contains("Removed secret generated, no longer used"), progress.toString());
				assertThrows(ParameterNotFoundException.class,
						() -> ssm.getParameter((request) -> request.name(SECRETS_PATH + "generated")));
				assertEquals("old", ssm.getParameter((request) -> request.name(OTHER_SECRETS_PATH + "removed.secret")
						.withDecryption(true)).parameter().value(), "Another application's kept");

				// Nothing more to remove the next time
				progress.clear();
				none.deploy();
				assertFalse(progress.stream().anyMatch((line) -> line.startsWith("Removed secret")), progress.toString());

				// Removing the application, as last deployed with secrets, takes them
				using.deploy();
				ssm.getParameter((request) -> request.name(SECRETS_PATH + "generated"));
				none.destroy();
				assertThrows(ParameterNotFoundException.class,
						() -> ssm.getParameter((request) -> request.name(SECRETS_PATH + "generated")));
			} finally {
				none.destroy();
				ssm.deleteParameter((request) -> request.name(OTHER_SECRETS_PATH + "removed.secret"));
			}
		}
	}

	/**
	 * Writes a small deployment, with a part reading what is deployed, as the
	 * user pool's does, when <code>isPart</code>.
	 */
	private static Deployer partDeployer(Path directory, boolean isPart, List<String> progress) throws Exception {
		CloudFormationTemplate main = new CloudFormationTemplate();
		main.addResource("Topic", "AWS::SNS::Topic", Map.of());
		if (isPart) {
			main.addResource("Pool", "AWS::SNS::Topic", Map.of());
			main.setting(POOL_SETTING, CloudFormationTemplate.ref("Pool"));
			main.afterDeployment("test:pool", "deployer-test", Map.of("Mode", "pool"));
		}
		Path written = Files.createDirectories(directory.resolve(isPart ? "part" : "none")).resolve("deployment");
		ApplicationAssembly.write(main, List.of(), written);
		return new Deployer(new Deployer.Configuration(written, APPLICATION, Region.US_EAST_1, emulatorAccess())
				.progress(progress::add).timing(Duration.ofMillis(100), Duration.ofMinutes(2)));
	}

	@UsesAwsEmulatorTest
	public void deploysAPartAddedAgain(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Deployer with = partDeployer(directory, true, progress);
		Deployer without = partDeployer(directory, false, progress);
		try {
			with.deploy();
			assertEquals("first", seen.get("pool"), "Asked on the first deploy");
			seen.remove("pool");
			with.deploy();
			assertEquals("none", seen.get("pool"), "Not asked once deployed");

			// Taken away, then added again, finding none of its settings in what
			// is deployed, so asked as on its first deploy
			without.deploy();
			seen.remove("pool");
			with.deploy();
			assertEquals("first", seen.get("pool"), "Asked again");
		} finally {
			with.destroy();
		}
	}

	@UsesAwsEmulatorTest
	public void deploysWithTheDeployRole(@TempDir Path directory) throws Exception {
		String role = "arn:aws:iam::000000000000:role/deployer-test-deploy";
		Deployer deployer = new Deployer(configuration(directory, new ArrayList<>()).deployRole(role));
		try {
			Deployer.Result result = deployer.deploy();

			// Each stack made by CloudFormation taking the role, not with the caller's rights
			try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
				for (String stack : result.getStackNames().values()) {
					assertEquals(role,
							cloudFormation.describeStacks((request) -> request.stackName(stack)).stacks().get(0).roleARN(),
							stack);
				}
			}
		} finally {
			deployer.destroy();
		}
	}

	@UsesAwsEmulatorTest
	public void rolesCarryTheBoundary(@TempDir Path directory) throws Exception {
		String boundary;
		try (IamClient iam = emulator.client(IamClient.builder())) {
			boundary = iam.createPolicy((request) -> request.policyName("deployer-test-boundary").policyDocument(
					"{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"logs:*\",\"Resource\":\"*\"}]}"))
					.policy().arn();
		}
		Deployer deployer = new Deployer(configuration(directory, new ArrayList<>()).permissionsBoundary(boundary));
		try {
			String role = deployer.deploy().getOutputs().get("Main").get("RoleName");
			try (IamClient iam = emulator.client(IamClient.builder())) {
				assertEquals(boundary, iam.getRole((request) -> request.roleName(role)).role().permissionsBoundary()
						.permissionsBoundaryArn(), "Role carries the boundary");
			}
		} finally {
			deployer.destroy();
			try (IamClient iam = emulator.client(IamClient.builder())) {
				iam.deletePolicy((request) -> request.policyArn(boundary));
			}
		}
	}

	/**
	 * As long as an application's name may be, so CloudFormation would cut it.
	 */
	private static final String LONGEST = "an-application-named-as-long-as-is-allow";

	@UsesAwsEmulatorTest
	public void longestNameIsNeverCut(@TempDir Path directory) throws Exception {
		assertEquals(40, LONGEST.length());
		assertThrows(IllegalArgumentException.class,
				() -> new Deployer.Configuration(directory, LONGEST + "e", Region.US_EAST_1, emulatorAccess()));
		Deployer deployer = new Deployer(configuration(directory, new ArrayList<>(), true, LONGEST));
		try {
			deployer.deploy();
			Map<String, String> names = namesMade(LONGEST);
			names.putAll(namesMade(Deployer.codeStackName(LONGEST)));
			assertEquals(Set.of("Files", "People", "WebBucket", "Role", "CodeBucket"), names.keySet());
			names.forEach((id, name) -> assertTrue(name.startsWith(LONGEST + "-"), id + " is " + name));

			// Deployed again, each is the same one
			deployer.deploy();
			Map<String, String> again = namesMade(LONGEST);
			again.putAll(namesMade(Deployer.codeStackName(LONGEST)));
			assertEquals(names, again);
		} finally {
			deployer.destroy();
		}
	}

	/**
	 * Obtains the name of each bucket and role of a stack.
	 */
	private static Map<String, String> namesMade(String stack) throws Exception {
		Map<String, String> names = new java.util.TreeMap<>();
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			cloudFormation.describeStackResources((request) -> request.stackName(stack)).stackResources().stream()
					.filter((resource) -> Set.of("AWS::S3::Bucket", "AWS::IAM::Role").contains(resource.resourceType()))
					.forEach((resource) -> names.put(resource.logicalResourceId(), resource.physicalResourceId()));
		}
		return names;
	}

	@Test
	public void namesOnlyWhatWouldBeCut() {
		String template = "{\"Resources\":{\"FilesBucketWeb\":{\"Type\":\"AWS::S3::Bucket\"},"
				+ "\"RoleApp\":{\"Type\":\"AWS::IAM::Role\",\"Properties\":{\"Path\":\"/\"}},"
				+ "\"RoleOfALongerName\":{\"Type\":\"AWS::IAM::Role\"},\"Topic\":{\"Type\":\"AWS::SNS::Topic\"}}}";
		assertEquals(template, Deployer.withFullNames(template, null, "shop", "shop"), "Short, so CloudFormation names it");

		// Named with the whole of the application's name, within what AWS allows
		String named = Deployer.withFullNames(template, null, LONGEST, LONGEST);
		JsonNode resources = new ObjectMapper().readTree(named).path("Resources");
		String bucket = resources.path("FilesBucketWeb").path("Properties").path("BucketName").asString();
		assertTrue(bucket.matches(LONGEST + "-filesbuck-[0-9a-f]{12}"), bucket);
		assertEquals(63, bucket.length());
		String role = resources.path("RoleOfALongerName").path("Properties").path("RoleName").asString();
		assertTrue(role.startsWith(LONGEST + "-") && (role.length() <= 64), role);
		assertFalse(resources.path("RoleApp").path("Properties").has("RoleName"), "Fits, so CloudFormation names it");
		assertFalse(resources.path("Topic").has("Properties"));

		// Deployed, so keeps its name, and one CloudFormation named is never replaced
		assertEquals(named, Deployer.withFullNames(template, named, LONGEST, LONGEST));
		assertEquals(template, Deployer.withFullNames(template, template, LONGEST, LONGEST));
	}

	@Test
	public void boundaryOnlyOnRoles() {
		String template = "{\"Resources\":{\"Role\":{\"Type\":\"AWS::IAM::Role\",\"Properties\":{\"Path\":\"/\"}},"
				+ "\"Bare\":{\"Type\":\"AWS::IAM::Role\"},\"Bucket\":{\"Type\":\"AWS::S3::Bucket\"}}}";
		String bounded = Deployer.withBoundary(template, "arn:aws:iam::1:policy/b");
		assertEquals("{\"Resources\":{\"Role\":{\"Type\":\"AWS::IAM::Role\",\"Properties\":{\"Path\":\"/\","
				+ "\"PermissionsBoundary\":\"arn:aws:iam::1:policy/b\"}},\"Bare\":{\"Type\":\"AWS::IAM::Role\","
				+ "\"Properties\":{\"PermissionsBoundary\":\"arn:aws:iam::1:policy/b\"}},\"Bucket\":{\"Type\":\"AWS::S3::Bucket\"}}}",
				bounded);
		String noRoles = "{\"Resources\":{\"Bucket\":{\"Type\":\"AWS::S3::Bucket\"}}}";
		assertEquals(noRoles, Deployer.withBoundary(noRoles, "arn:aws:iam::1:policy/b"), "Unchanged");
	}

	@UsesAwsEmulatorTest
	public void secretOfTheStackMadeOnceAndKept(@TempDir Path directory) throws Exception {
		String application = "generated-test";
		List<String> progress = new ArrayList<>();
		List<String> seenKeys = new ArrayList<>();
		for (String change : new String[] { "first", "second" }) {
			CloudFormationTemplate main = new CloudFormationTemplate();
			main.generatedParameter("DoorKey", "Secret");
			main.addResource("Files", "AWS::S3::Bucket",
					Map.of("Tags", List.of(Map.of("Key", "door", "Value", CloudFormationTemplate.ref("DoorKey")),
							Map.of("Key", "change", "Value", change))));
			main.output("FilesName", CloudFormationTemplate.ref("Files"));
			Path written = directory.resolve(change);
			ApplicationAssembly.write(main, List.of("app"), written);
			Deployer deployer = new Deployer(new Deployer.Configuration(written, application, Region.US_EAST_1,
					emulatorAccess()).progress(progress::add).timing(Duration.ofMillis(100), Duration.ofMinutes(2)));
			deployer.deploy();
			try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder());
					S3Client s3 = emulator.client(S3Client.builder())) {
				String bucket = cloudFormation
						.describeStacks((request) -> request.stackName(Deployer.stackName(application, "Main"))).stacks()
						.get(0).outputs().get(0).outputValue();
				Map<String, String> tags = new java.util.HashMap<>();
				s3.getBucketTagging((request) -> request.bucket(bucket)).tagSet()
						.forEach((tag) -> tags.put(tag.key(), tag.value()));
				assertEquals(change, tags.get("change"), "Updated");
				seenKeys.add(tags.get("door"));
			}
			if (change.equals("second")) {
				deployer.destroy();
			}
		}
		assertTrue(seenKeys.get(0).matches("[0-9a-f]{64}"), "Random, 32 bytes");
		assertEquals(seenKeys.get(0), seenKeys.get(1), "Kept");
		assertFalse(progress.toString().contains(seenKeys.get(0)), "Never told");
	}

	@UsesAwsEmulatorTest
	public void saysWhatWasNotAnswered(@TempDir Path directory) throws Exception {
		Deployer deployer = new Deployer(configuration(directory, new ArrayList<>()).answers((ask) -> Optional.empty()));
		try {
			assertEquals(List.of("test.password"), deployer.deploy().getUnanswered(), "So it is asked after");
		} finally {
			deployer.destroy();
		}
	}

	@UsesAwsEmulatorTest
	public void secretToProvideMissingChangesNothing(@TempDir Path directory) throws Exception {
		Deployer.Configuration configuration = configuration(directory, new ArrayList<>())
				.providedSecrets((name) -> Optional.empty());
		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> new Deployer(configuration).deploy());
		assertTrue(failure.getMessage().contains("provided (Given by the person)"), failure.getMessage());
		assertFalse(failure.getMessage().contains("provided-value"), "Never a value");
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			assertTrue(cloudFormation.listStacks().stackSummaries().stream()
					.filter((summary) -> !summary.stackStatusAsString().equals("DELETE_COMPLETE"))
					.noneMatch((summary) -> summary.stackName().startsWith(APPLICATION)), "Nothing created");
		}
	}

	@UsesAwsEmulatorTest
	public void poorAnswerChangesNothing(@TempDir Path directory) throws Exception {
		Deployer.Configuration configuration = configuration(directory, new ArrayList<>())
				.answers((ask) -> Optional.of("too-short"));
		IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
				() -> new Deployer(configuration).deploy());
		assertEquals("Test password: Use at least 12 characters", failure.getMessage());
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			assertTrue(cloudFormation.listStacks().stackSummaries().stream()
					.filter((summary) -> !summary.stackStatusAsString().equals("DELETE_COMPLETE"))
					.noneMatch((summary) -> summary.stackName().startsWith(APPLICATION)), "Nothing created");
		}

		// Nor can work run again on what is not deployed
		IllegalStateException notDeployed = assertThrows(IllegalStateException.class,
				() -> new Deployer(configuration).run("deployer-test", Map.of("Mode", "again")));
		assertTrue(notDeployed.getMessage().contains("not deployed"), notDeployed.getMessage());
	}

	@UsesAwsEmulatorTest
	public void uploadsLargeCodeInParts(@TempDir Path directory) throws Exception {
		// Larger than AWS Emulator takes at once, in parts of differing sizes
		byte[] code = new byte[(Deployer.UPLOAD_PART_SIZE * 2) + 1234];
		new java.util.Random(42).nextBytes(code);
		Path archive = Files.write(directory.resolve("code.zip"), code);
		try (S3Client s3 = emulator.client(S3Client.builder().forcePathStyle(true))) {
			s3.createBucket((request) -> request.bucket("large-code"));
			Deployer.upload(s3, "large-code", "code/app.zip", archive);
			assertArrayEquals(code, s3.getObjectAsBytes((request) -> request.bucket("large-code").key("code/app.zip"))
					.asByteArray());
		}
	}

	@UsesAwsEmulatorTest
	public void pushesFetchesAndDeletesWithTheRepository(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Deployer deployer = new Deployer(new Deployer.Configuration(directory, "push-test", Region.US_EAST_1,
				emulatorAccess()).progress(progress::add).timing(Duration.ofMillis(100), Duration.ofMinutes(2)));

		// A project with its first change
		Path project = directory.resolve("project");
		Files.createDirectories(project);
		git(project, "init", "-q", "-b", "main");
		Files.writeString(project.resolve("README.md"), "Shop");
		git(project, "add", "README.md");
		git(project, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q", "-m", "First");

		// Nowhere to push or fetch until the repository is made
		assertEquals(CodePush.Status.GONE, deployer.push(project, "main").status());
		assertEquals(CodePush.Status.GONE, deployer.fetch(project, "main").status());
		assertEquals(CodePush.Status.GONE, deployer.deleteBranch(project, "main").status());
		deployer.ensureOperations("1.0.0", "public.ecr.aws/u7x5u0t4/officebuild");
		try {

			// Pushed to the operations stack's repository
			CodePush.Result pushed = deployer.push(project, "main");
			assertEquals(CodePush.Status.PUSHED, pushed.status(), pushed.output());
			try (software.amazon.awssdk.services.codecommit.CodeCommitClient codeCommit = emulator
					.client(software.amazon.awssdk.services.codecommit.CodeCommitClient.builder())) {
				assertEquals(git(project, "rev-parse", "HEAD"), codeCommit
						.getBranch((request) -> request.repositoryName("push-test").branchName("main")).branch()
						.commitId());
			}

			// Signed with the session's keys, though AWS Emulator checks only the key, so
			// the signature is checked by CodePushTest

			// Fetched to another computer, as where it is kept
			Path other = directory.resolve("other");
			Files.createDirectories(other);
			git(other, "init", "-q", "-b", "main");
			CodePush.Result fetched = deployer.fetch(other, "main");
			assertEquals(CodePush.Status.FETCHED, fetched.status(), fetched.output());
			assertEquals(git(project, "rev-parse", "HEAD"),
					git(other, "rev-parse", CodePush.FETCHED_PREFIX + "main"));

			// A branch not kept is not fetched
			assertEquals(CodePush.Status.NOT_FOUND, deployer.fetch(other, "missing").status());

			// Refused when the repository has what the branch has not
			git(project, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q", "--amend",
					"-m", "Changed");
			assertEquals(CodePush.Status.REJECTED, deployer.push(project, "main").status());

			// Replaced when forced, as a prototype's branch is once rewritten
			git(project, "branch", "change/1");
			assertEquals(CodePush.Status.PUSHED, deployer.push(project, "change/1").status());
			git(project, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q", "--amend",
					"-m", "Rewritten");
			git(project, "branch", "-f", "change/1");
			assertEquals(CodePush.Status.REJECTED, deployer.push(project, "change/1").status());
			assertEquals(CodePush.Status.PUSHED, deployer.push(project, "change/1", true).status());
			assertEquals(CodePush.Status.FETCHED, deployer.fetch(other, "change/1").status());
			assertEquals(git(project, "rev-parse", "change/1"), git(other, "rev-parse", CodePush.FETCHED_PREFIX + "change/1"));

			// Another branch pushed, then deleted, and deleted again once not there
			git(project, "branch", "release");
			assertEquals(CodePush.Status.PUSHED, deployer.push(project, "release").status());
			CodePush.Result deleted = deployer.deleteBranch(project, "release");
			assertEquals(CodePush.Status.DELETED, deleted.status(), deleted.output());
			assertEquals(CodePush.Status.NOT_FOUND, deployer.fetch(other, "release").status());
			assertEquals(CodePush.Status.DELETED, deployer.deleteBranch(project, "release").status());
			assertEquals(CodePush.Status.FETCHED, deployer.fetch(other, "main").status(), "Others kept");

			// The lock: taken only when not there, so of two computers only the first has it
			String person = "-c user.name=Person -c user.email=person@example.com";
			git(project, (person + " commit -q --allow-empty -m Mine").split(" "));
			git(project, "branch", "-f", "release");
			String mine = git(project, "rev-parse", "release");
			CodePush.Result locked = deployer.pushLeased(project, "release", CodePush.NOT_THERE);
			assertEquals(CodePush.Status.PUSHED, locked.status(), locked.output());
			assertEquals(CodePush.Status.FETCHED, deployer.fetch(other, "main").status());
			git(other, "checkout", "-q", "-B", "release", CodePush.FETCHED_PREFIX + "main");
			git(other, (person + " commit -q --allow-empty -m Theirs").split(" "));
			String theirs = git(other, "rev-parse", "release");
			assertEquals(CodePush.Status.REJECTED, deployer.pushLeased(other, "release", CodePush.NOT_THERE).status(),
					"Already taken");

			// Taken in its place only as last seen, so a lock that moved since is not lost
			assertEquals(CodePush.Status.REJECTED, deployer.pushLeased(other, "release", theirs).status(),
					"Not as seen");
			CodePush.Result taken = deployer.pushLeased(other, "release", mine);
			assertEquals(CodePush.Status.PUSHED, taken.status(), taken.output());
			assertEquals(CodePush.Status.FETCHED, deployer.fetch(project, "release").status());
			assertEquals(theirs, git(project, "rev-parse", CodePush.FETCHED_PREFIX + "release"));

			// Let go only while still as last seen, so another's lock is never deleted
			assertEquals(CodePush.Status.REJECTED, deployer.deleteBranchLeased(project, "release", mine).status());
			assertEquals(CodePush.Status.FETCHED, deployer.fetch(project, "release").status(), "Still held");
			CodePush.Result letGo = deployer.deleteBranchLeased(other, "release", theirs);
			assertEquals(CodePush.Status.DELETED, letGo.status(), letGo.output());
			assertEquals(CodePush.Status.NOT_FOUND, deployer.fetch(project, "release").status());
			assertEquals(CodePush.Status.DELETED, deployer.deleteBranchLeased(other, "release", theirs).status(),
					"Not there is let go");

		} finally {
			try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
				cloudFormation.deleteStack((request) -> request.stackName(Operations.stackName("push-test")));
			}
			Thread.sleep(2000);
			try (software.amazon.awssdk.services.codecommit.CodeCommitClient codeCommit = emulator
					.client(software.amazon.awssdk.services.codecommit.CodeCommitClient.builder())) {
				codeCommit.deleteRepository((request) -> request.repositoryName("push-test"));
			}
		}
	}

	@UsesAwsEmulatorTest
	public void savesThenRestoresTheCodeWithEveryBranch(@TempDir Path directory) throws Exception {
		Deployer deployer = new Deployer(new Deployer.Configuration(directory, "save-test", Region.US_EAST_1,
				emulatorAccess()).timing(Duration.ofMillis(100), Duration.ofMinutes(2)));
		Path saved = directory.resolve("saved");
		assertFalse(deployer.saveCode(saved), "No repository, so nothing saved");
		Path project = directory.resolve("project");
		Files.createDirectories(project);
		git(project, "init", "-q", "-b", "main");
		Files.writeString(project.resolve("README.md"), "Shop");
		git(project, "add", "README.md");
		git(project, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q", "-m", "First");
		git(project, "branch", "release");
		git(project, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q",
				"--allow-empty", "-m", "Live");
		try {
			deployer.ensureRepository();
			assertFalse(deployer.saveCode(saved), "No branch, so nothing saved");
			assertEquals(CodePush.Status.PUSHED, deployer.push(project, "main").status());
			assertEquals(CodePush.Status.PUSHED, deployer.push(project, "release").status());
			assertTrue(deployer.saveCode(saved));
			assertEquals(git(project, "rev-parse", "main"),
					CodePush.bundleHead(saved.resolve(Deployer.CODE_BUNDLE), "main"));

			// Restored into an account without the repository
			try (software.amazon.awssdk.services.codecommit.CodeCommitClient codeCommit = emulator
					.client(software.amazon.awssdk.services.codecommit.CodeCommitClient.builder())) {
				codeCommit.deleteRepository((request) -> request.repositoryName("save-test"));
			}
			assertTrue(deployer.restoreCode(saved));
			Path other = directory.resolve("other");
			Files.createDirectories(other);
			git(other, "init", "-q", "-b", "main");
			for (String branch : new String[] { "main", "release" }) {
				assertEquals(CodePush.Status.FETCHED, deployer.fetch(other, branch).status());
				assertEquals(git(project, "rev-parse", branch), git(other, "rev-parse", CodePush.FETCHED_PREFIX + branch));
			}
		} finally {
			try (software.amazon.awssdk.services.codecommit.CodeCommitClient codeCommit = emulator
					.client(software.amazon.awssdk.services.codecommit.CodeCommitClient.builder())) {
				codeCommit.deleteRepository((request) -> request.repositoryName("save-test"));
			}
		}
	}

	static String git(Path folder, String... arguments) throws Exception {
		List<String> command = new ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes()).trim();
		assertEquals(0, process.waitFor(), output);
		return output;
	}

	@Test
	public void filesTyped() {
		assertEquals("text/javascript; charset=utf-8", Deployer.contentType("assets/index-a1.js"));
		assertEquals("image/webp", Deployer.contentType("logo.WEBP"));
		assertEquals("application/octet-stream", Deployer.contentType("README"));
		assertEquals("no-cache", Deployer.cacheControl("index.html"));
	}

	@Test
	public void applicationNamed() {
		assertThrows(IllegalArgumentException.class,
				() -> new Deployer.Configuration(Path.of("."), "Has Spaces", Region.US_EAST_1, null));
		assertEquals("check-edgefirst", Deployer.stackName("check", "EdgeFirst"));
		assertEquals("check", Deployer.stackName("check", "Main"));
	}

}
