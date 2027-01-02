package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.codecommit.CodeCommitClient;
import software.amazon.awssdk.services.codecommit.model.RepositoryDoesNotExistException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import software.amazon.awssdk.services.ssm.model.ParameterType;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Tests {@link TakeDown} against AWS Emulator: nothing removed until
 * confirmed, then the stacks, the repository and what is named after the
 * application, but never another application's whose name starts with it.
 *
 * @author Daniel Sagenschneider
 */
public class TakeDownTest {

	private static final String APPLICATION = "takedown-test";

	private static final String OTHER = APPLICATION + "-shop";

	private static final String ROLE_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
			+ "\"Principal\":{\"Service\":\"lambda.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

	/**
	 * Secret the deployment declares, kept in AWS.
	 */
	private static final String SECRET = "/" + APPLICATION + "/session.key";

	/**
	 * Secret the deployment declares, never made, so never found.
	 */
	private static final String NEVER_MADE = "/" + APPLICATION + "/captcha.key";

	@RegisterExtension
	@Order(1)
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	@TempDir
	Path deployment;

	/**
	 * What is in <code>us-east-1</code> without a stack is found and removed, the
	 * plan before the distribution's stack.
	 */
	@UsesAwsEmulatorTest
	public void takesDownEdgeWithoutStacks() throws Exception {
		FakeEdge aws = new FakeEdge();
		String application = "takedown-edge";
		aws.parts().deploy(application, "EdgeFirst",
				"{\"Resources\":{\"WebAcl\":{\"Type\":\"AWS::WAFv2::WebACL\",\"Properties\":{\"Name\":"
						+ "{\"Fn::Sub\":\"${AWS::StackName}\"},\"DefaultAction\":{\"Allow\":{}},\"Rules\":[]}}}}",
				java.util.Map.of());
		aws.parts().deploy(application, "EdgeLast",
				"{\"Resources\":{\"Plan\":{\"Type\":\"AWS::PricingPlanManager::Subscription\",\"Properties\":"
						+ "{\"PlanFamily\":\"CloudFront\",\"PlanTier\":\"FREE\",\"ResourceArns\":[{\"Ref\":\"Arn\"}]}}}}",
				java.util.Map.of("Arn", aws.firewalls.get(application + "-edgefirst").arn()));
		aws.changes.clear();
		TakeDown takeDown = new TakeDown(application, Region.US_EAST_1, DeployerTest.emulatorAccess(emulator),
				(message) -> {
				}).edgeParts(aws.parts()).waits(Duration.ZERO, Duration.ofMillis(100), Duration.ofMinutes(1));
		TakeDown.Result found = takeDown.run(null);
		assertEquals(TakeDown.Status.CONFIRM_NEEDED, found.status());
		assertEquals(List.of("plan", "firewall"), found.found().stream().map(TakeDown.Part::kind).toList());
		assertEquals(List.of(), aws.changes, "Nothing removed");
		assertEquals(TakeDown.Status.REMOVED, takeDown.run(application).status());
		assertEquals(List.of("cancel plan", "delete firewall"), aws.changes);
		assertEquals(TakeDown.Status.NOTHING_FOUND, takeDown.run(application).status());
	}

	@UsesAwsEmulatorTest
	public void takesDown() throws Exception {
		try {
			this.setUp();

			// Not confirmed, so only found
			List<String> progress = new ArrayList<>();
			TakeDown.Result found = this.takeDown(progress, true).run(null);
			assertEquals(TakeDown.Status.CONFIRM_NEEDED, found.status());
			Set<String> parts = names(found.found());
			for (String part : new String[] { "stack " + APPLICATION, "stack " + APPLICATION + "-edgefirst",
					"repository " + APPLICATION, "bucket " + APPLICATION + "-left", "table " + APPLICATION + "-items",
					"log_group /aws/lambda/" + APPLICATION + "-app", "role " + APPLICATION + "-left",
					"secret " + SECRET }) {
				assertTrue(parts.contains(part), part + " in " + parts);
			}
			assertFalse(parts.stream().anyMatch((part) -> part.contains(OTHER)), "Never another's: " + parts);
			assertFalse(parts.contains("secret " + NEVER_MADE), "Only secrets kept: " + parts);
			assertTrue(stackExists(APPLICATION), "Nothing removed");

			// Wrong name, so still only found
			assertEquals(TakeDown.Status.CONFIRM_NEEDED, this.takeDown(progress, true).run("takedown").status());
			assertTrue(stackExists(APPLICATION), "Nothing removed");

			// Without asking, the repository is kept
			assertFalse(names(this.takeDown(progress, false).run(null).found()).contains("repository " + APPLICATION));

			// Confirmed, so removed
			TakeDown.Result removed = this.takeDown(progress, true).run(APPLICATION);
			assertEquals(TakeDown.Status.REMOVED, removed.status(), removed.left().toString());
			assertFalse(stackExists(APPLICATION));
			assertFalse(stackExists(APPLICATION + "-edgefirst"));
			try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
				assertThrows(RepositoryDoesNotExistException.class,
						() -> codeCommit.getRepository((request) -> request.repositoryName(APPLICATION)));
			}
			try (IamClient iam = emulator.client(IamClient.builder())) {
				for (String role : new String[] { APPLICATION + "-left", TakeDown.cleanupRoleName(APPLICATION) }) {
					assertThrows(NoSuchEntityException.class, () -> iam.getRole((request) -> request.roleName(role)),
							role);
				}
				iam.getRole((request) -> request.roleName(OTHER + "-role")); // another's kept
			}
			try (S3Client s3 = emulator.client(S3Client.builder().forcePathStyle(true))) {
				Set<String> buckets = s3.listBuckets().buckets().stream().map((bucket) -> bucket.name())
						.collect(Collectors.toSet());
				assertFalse(buckets.contains(APPLICATION + "-left"), buckets.toString());
				assertTrue(buckets.contains(OTHER + "-files"), "Another's kept: " + buckets);
			}
			assertTrue(stackExists(OTHER), "Another's kept");
			try (SsmClient ssm = emulator.client(SsmClient.builder())) {
				assertThrows(ParameterNotFoundException.class, () -> ssm.getParameter((request) -> request.name(SECRET)));
			}

			// Nothing left
			TakeDown.Result again = this.takeDown(progress, true).run(APPLICATION);
			assertEquals(TakeDown.Status.NOTHING_FOUND, again.status(), again.toString());

		} finally {
			// The other application's
			try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder());
					S3Client s3 = emulator.client(S3Client.builder().forcePathStyle(true))) {
				cloudFormation.deleteStack((request) -> request.stackName(OTHER));
				try {
					s3.deleteObject((request) -> request.bucket(OTHER + "-files").key("file"));
					s3.deleteBucket((request) -> request.bucket(OTHER + "-files"));
				} catch (RuntimeException ex) {
					// Already removed
				}
			}
			try (IamClient iam = emulator.client(IamClient.builder())) {
				iam.deleteRolePolicy((request) -> request.roleName(OTHER + "-role").policyName("logs"));
				iam.deleteRole((request) -> request.roleName(OTHER + "-role"));
			} catch (RuntimeException ex) {
				// Already removed
			}
		}
	}

	private TakeDown takeDown(List<String> progress, boolean isDeleteRepository) {
		return new TakeDown(APPLICATION, Region.US_EAST_1, DeployerTest.emulatorAccess(emulator), progress::add)
				.deployment(this.deployment).deleteRepository(isDeleteRepository)
				.waits(Duration.ZERO, Duration.ofMillis(100), Duration.ofMinutes(2));
	}

	/**
	 * Makes the application's stacks, its repository and what stacks leave, and
	 * another application's stack and bucket.
	 */
	private void setUp() throws Exception {
		String topic = "{\"Resources\":{\"Topic\":{\"Type\":\"AWS::SNS::Topic\"}}}";
		String bucket = "{\"Resources\":{\"Files\":{\"Type\":\"AWS::S3::Bucket\"}},"
				+ "\"Outputs\":{\"Files\":{\"Value\":{\"Ref\":\"Files\"}}}}";
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			for (String[] stack : new String[][] { { APPLICATION, bucket }, { APPLICATION + "-edgefirst", topic },
					{ OTHER, topic } }) {
				cloudFormation.createStack((request) -> request.stackName(stack[0]).templateBody(stack[1]));
				cloudFormation.waiter().waitUntilStackCreateComplete((request) -> request.stackName(stack[0]));
			}

			// The stack's bucket holds files, so must be emptied
			String files = cloudFormation.describeStacks((request) -> request.stackName(APPLICATION)).stacks().get(0)
					.outputs().get(0).outputValue();
			try (S3Client s3 = emulator.client(S3Client.builder().forcePathStyle(true))) {
				s3.putObject((request) -> request.bucket(files).key("index.html"), RequestBody.fromString("<html/>"));
				for (String name : new String[] { APPLICATION + "-left", OTHER + "-files" }) {
					s3.createBucket((request) -> request.bucket(name));
					s3.putObject((request) -> request.bucket(name).key("file"), RequestBody.fromString("kept"));
				}
			}
		}
		// The deployment from this computer declares its secrets, one kept
		Files.writeString(this.deployment.resolve("deployment.json"), "{\"Format\":\"officecloud.deployment\","
				+ "\"Version\":1,\"SecretsPath\":\"/" + APPLICATION + "\",\"Secrets\":["
				+ "{\"Name\":\"session.key\",\"Source\":\"GENERATED_KEY\",\"Description\":\"Sessions\"},"
				+ "{\"Name\":\"captcha.key\",\"Source\":\"GENERATED_KEY\",\"Description\":\"Captcha\"}]}");
		try (SsmClient ssm = emulator.client(SsmClient.builder())) {
			ssm.putParameter((request) -> request.name(SECRET).value("not a real key").type(ParameterType.SECURE_STRING));
		}
		try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
			codeCommit.createRepository((request) -> request.repositoryName(APPLICATION));
		}
		try (DynamoDbClient dynamo = emulator.client(DynamoDbClient.builder())) {
			dynamo.createTable((request) -> request.tableName(APPLICATION + "-items")
					.billingMode(BillingMode.PAY_PER_REQUEST)
					.attributeDefinitions((key) -> key.attributeName("id").attributeType(ScalarAttributeType.S))
					.keySchema((key) -> key.attributeName("id").keyType(KeyType.HASH)));
			dynamo.waiter().waitUntilTableExists((request) -> request.tableName(APPLICATION + "-items"));
		}
		try (CloudWatchLogsClient logs = emulator.client(CloudWatchLogsClient.builder())) {
			logs.createLogGroup((request) -> request.logGroupName("/aws/lambda/" + APPLICATION + "-app"));
		}
		try (IamClient iam = emulator.client(IamClient.builder())) {
			for (String role : new String[] { APPLICATION + "-left", OTHER + "-role" }) {
				iam.createRole((request) -> request.roleName(role).assumeRolePolicyDocument(ROLE_TRUST));
				iam.putRolePolicy((request) -> request.roleName(role).policyName("logs").policyDocument(
						"{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"logs:*\",\"Resource\":\"*\"}]}"));
			}
		}
	}

	private static boolean stackExists(String name) {
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			var stack = Deployer.describe(cloudFormation, name);
			return (stack != null) && !"DELETE_COMPLETE".equals(stack.stackStatusAsString());
		}
	}

	private static Set<String> names(List<TakeDown.Part> parts) {
		return parts.stream().map((part) -> part.kind() + " " + part.name()).collect(Collectors.toSet());
	}

}
