package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.codebuild.CodeBuildClient;
import software.amazon.awssdk.services.codecommit.CodeCommitClient;
import software.amazon.awssdk.services.iam.IamClient;

/**
 * Tests the operations stack against AWS Emulator: made with its repository,
 * pipeline, boundary and roles, read with fixed statuses, and pushed to.
 *
 * @author Daniel Sagenschneider
 */
public class OperationsTest {

	private static final String APPLICATION = "operations-test";

	private static final String IMAGES = "000000000000.dkr.ecr.us-east-1.amazonaws.com/officebuild";

	@RegisterExtension
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	@Test
	public void statusFromVersion() {
		assertEquals(Operations.Status.none, Operations.Status.of(null));
		assertEquals(Operations.Status.current, Operations.Status.of(String.valueOf(Operations.VERSION)));
		assertEquals(Operations.Status.older, Operations.Status.of(String.valueOf(Operations.VERSION - 1)));
		assertEquals(Operations.Status.newer, Operations.Status.of(String.valueOf(Operations.VERSION + 1)));
		assertEquals(Operations.Status.newer, Operations.Status.of("2.0"), "Not understood, so never changed");
	}

	@Test
	public void imagesOfVersion() {
		assertEquals(Operations.IMAGE_REPOSITORY, Operations.imageRepository(null, "1.0.0", () -> {
			throw new AssertionError("Account not needed for a published version");
		}, "us-east-1"));
		assertEquals("123456789012.dkr.ecr.ap-southeast-2.amazonaws.com/officebuild",
				Operations.imageRepository(" ", "1.0.0-SNAPSHOT", () -> "123456789012", "ap-southeast-2"),
				"Not published, so from the account's own ECR");
		assertEquals(IMAGES, Operations.imageRepository(IMAGES, "1.0.0-SNAPSHOT", () -> "123456789012", "us-east-1"),
				"Given");
	}

	@Test
	public void buildReadsTheCodeGivenItInTheArtifactsBucket() {
		// The Artifacts bucket is named after the operations stack, which the build
		// is denied, and AWS Emulator does not enforce IAM, so checked here
		String template = Operations.template();
		String build = template.substring(template.indexOf("  BuildRole:"), template.indexOf("  Deploy:\n"));
		assertTrue(build.contains("Action: s3:GetObject\n                Resource: !Sub \"${Artifacts.Arn}/*\""),
				"Build allowed to read the code given it");
		String deny = build.substring(build.indexOf("- Effect: Deny"));
		assertTrue(deny.contains("NotAction: s3:GetObject"), "Deny leaves reading the code given it: " + deny);
		assertTrue(deny.contains("${Application}-operations-*/*"), "Else denied the operations stack's bucket");
	}

	@Test
	public void codeKeptApartAndDeployedOnlyWhenARunIsStarted() {
		String template = Operations.template();
		assertFalse(template.contains("AWS::CodeCommit::Repository"), "No stack holds the code");
		assertFalse(template.contains("AWS::Events::Rule"), "A push starts no run");
		assertTrue(template.contains("BranchName: " + Operations.RELEASE_BRANCH + "\n"), "Deploys the release branch");
		assertTrue(template.contains("- Name: " + Operations.SOURCE_ACTION + "\n          Actions:\n            - Name: "
				+ Operations.SOURCE_ACTION + "\n"), "A run names the commit of its source action");
	}

	@Test
	public void templateVersionMatches() {
		assertTrue(Operations.template().contains("  Version:\n    Description: Version of the operations stack, "
				+ "raised by OfficeBuild as it changes\n    Value: \"" + Operations.VERSION + "\"\n"),
				"Template's Version output is " + Operations.VERSION);
	}

	@Test
	public void partsMadeFromTheDeploysLog() {
		assertNull(Operations.partsMade(java.util.List.of()), "Not begun");
		assertNull(Operations.partsMade(java.util.List.of("[INFO] Creating shop-code")), "None told");
		assertEquals(new Operations.Parts(0, 25),
				Operations.partsMade(java.util.List.of("[INFO] Made 0 of 25 parts of shop\n")));

		// The latest told of each stack, all together
		assertEquals(new Operations.Parts(14, 27),
				Operations.partsMade(java.util.List.of("[INFO] Made 0 of 2 parts of shop-code\n",
						"[INFO] Made 2 of 2 parts of shop-code\n", "[INFO] Uploading", "[INFO] Made 3 of 25 parts of shop\n",
						"[INFO] Made 12 of 25 parts of shop\n")));
	}

	@Test
	public void checkVersionStatusFromItsLog() {
		assertEquals("image_not_found", Operations
				.checkVersionStatus("OFFICEBUILD_PIPELINE {\"status\":\"image_not_found\",\"version\":\"1.0.0\"}"));
		assertEquals("image_set",
				Operations.checkVersionStatus("[Container] OFFICEBUILD_PIPELINE {\"status\": \"image_set\"}\n"));
		assertNull(Operations.checkVersionStatus("Running command set -e"));
		assertNull(Operations.checkVersionStatus(null));
	}

	@UsesAwsEmulatorTest
	public void makesReadsAndPushes(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Deployer deployer = new Deployer(new Deployer.Configuration(directory, APPLICATION, Region.US_EAST_1,
				DeployerTest.emulatorAccess(emulator)).progress(progress::add)
				.timing(Duration.ofMillis(100), Duration.ofMinutes(2)));
		try {
			assertEquals(Operations.Status.none, deployer.operationsStatus());
			assertEquals(Operations.Run.none, deployer.latestRun());

			// Made
			Map<String, String> outputs = deployer.ensureOperations("1.0.0", IMAGES);
			assertTrue(progress.contains("Creating the repository " + APPLICATION), progress.toString());
			assertTrue(progress.contains("Creating operations-test-operations"), progress.toString());
			assertEquals(Operations.Status.current, deployer.operationsStatus());
			assertEquals(String.valueOf(Operations.VERSION), outputs.get(Operations.VERSION_OUTPUT));
			assertEquals(APPLICATION, outputs.get(Operations.PIPELINE_OUTPUT));
			assertRepositoryNotTheStacks();

			// The deploy project starts on the image of the application's version
			try (CodeBuildClient codeBuild = emulator.client(CodeBuildClient.builder())) {
				assertEquals(IMAGES + ":1.0.0",
						codeBuild.batchGetProjects((request) -> request.names(APPLICATION + "-deploy")).projects()
								.get(0).environment().image());
			}

			// The boundary, and the narrow role lasting an hour at most
			try (IamClient iam = emulator.client(IamClient.builder())) {
				assertEquals(APPLICATION + "-boundary",
						iam.getPolicy((request) -> request.policyArn(outputs.get(Operations.BOUNDARY_OUTPUT)))
								.policy().policyName());
				String narrow = outputs.get(Operations.NARROW_ROLE_OUTPUT);
				assertEquals(3600, iam.getRole((request) -> request.roleName(narrow.substring(narrow.indexOf('/') + 1)))
						.role().maxSessionDuration());
			}

			// Again, nothing to do
			progress.clear();
			deployer.ensureOperations("1.0.0", IMAGES);
			assertTrue(progress.contains("operations-test-operations is current"), progress.toString());
			assertFalse(progress.contains("Creating the repository " + APPLICATION), progress.toString());

			// Pushed to its repository, not one of its own
			Path project = directory.resolve("project");
			Files.createDirectories(project);
			DeployerTest.git(project, "init", "-q", "-b", "main");
			Files.writeString(project.resolve("README.md"), "Shop");
			DeployerTest.git(project, "add", "README.md");
			DeployerTest.git(project, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q",
					"-m", "First");
			progress.clear();
			assertEquals(CodePush.Status.PUSHED, deployer.push(project, "main").status());
			assertTrue(progress.stream().noneMatch((line) -> line.contains("-repository")), progress.toString());
			try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
				assertEquals(DeployerTest.git(project, "rev-parse", "HEAD"), codeCommit
						.getBranch((request) -> request.repositoryName(APPLICATION).branchName("main")).branch()
						.commitId());
			}

			// The pipeline's run is read with a fixed status. AWS Emulator's builds run
			// in an environment of their own, so Check version can not pass there
			Operations.Run run = deployer.latestRun();
			assertTrue(List.of(Operations.Run.running, Operations.Run.failed).contains(run), run.name());

		} finally {
			try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
				cloudFormation.deleteStack((request) -> request.stackName(Operations.stackName(APPLICATION)));
			}
			Thread.sleep(2000);
		}

		// The code is kept when the stack is removed
		try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
			assertEquals(APPLICATION, codeCommit.getRepository((request) -> request.repositoryName(APPLICATION))
					.repositoryMetadata().repositoryName());
		}

		// Made again, it uses the repository kept, with the code in it
		try {
			progress.clear();
			deployer.ensureOperations("1.0.0", IMAGES);
			assertEquals(Operations.Status.current, deployer.operationsStatus());
			assertFalse(progress.contains("Creating the repository " + APPLICATION), progress.toString());
			assertRepositoryNotTheStacks();
			Path project = directory.resolve("project");
			Files.writeString(project.resolve("README.md"), "Shop again");
			DeployerTest.git(project, "add", "README.md");
			DeployerTest.git(project, "-c", "user.name=Person", "-c", "user.email=person@example.com", "commit", "-q",
					"-m", "Again");
			assertEquals(CodePush.Status.PUSHED, deployer.push(project, "main").status());

			// The repository deleted, with the stack current, is gone, then made again
			try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
				codeCommit.deleteRepository((request) -> request.repositoryName(APPLICATION));
			}
			assertEquals(CodePush.Status.GONE, deployer.push(project, "main").status());
			assertEquals(CodePush.Status.GONE, deployer.fetch(project, "main").status());
			progress.clear();
			deployer.ensureOperations("1.0.0", IMAGES);
			assertTrue(progress.contains("Creating the repository " + APPLICATION), progress.toString());
			assertTrue(progress.contains("operations-test-operations is current"), progress.toString());
			assertEquals(CodePush.Status.PUSHED, deployer.push(project, "main").status());
		} finally {
			try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
				cloudFormation.deleteStack((request) -> request.stackName(Operations.stackName(APPLICATION)));
			}
			Thread.sleep(2000);
			try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
				codeCommit.deleteRepository((request) -> request.repositoryName(APPLICATION));
			}
		}
	}

	/**
	 * Checks the repository is in the account, and not held by the operations
	 * stack.
	 */
	private static void assertRepositoryNotTheStacks() {
		try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
			assertEquals(APPLICATION, codeCommit.getRepository((request) -> request.repositoryName(APPLICATION))
					.repositoryMetadata().repositoryName());
		}
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			assertTrue(cloudFormation
					.describeStackResources((request) -> request.stackName(Operations.stackName(APPLICATION)))
					.stackResources().stream()
					.noneMatch((resource) -> "AWS::CodeCommit::Repository".equals(resource.resourceType())),
					"No stack holds the code");
		}
	}

	@UsesAwsEmulatorTest
	public void madeAgainAfterFailingToBeCreated(@TempDir Path directory) throws Exception {
		String application = "failed-test";
		String stack = Operations.stackName(application);
		List<String> progress = new ArrayList<>();
		Deployer deployer = new Deployer(new Deployer.Configuration(directory, application, Region.US_EAST_1,
				DeployerTest.emulatorAccess(emulator)).progress(progress::add)
				.timing(Duration.ofMillis(100), Duration.ofMinutes(2)));
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			try {
				// An earlier try made the repository, then failed, keeping it
				cloudFormation.createStack((request) -> request.stackName(stack).templateBody("""
						Resources:
						  Repository:
						    Type: AWS::CodeCommit::Repository
						    DeletionPolicy: Retain
						    Properties:
						      RepositoryName: failed-test
						  Fails:
						    Type: AWS::S3::Bucket
						    DependsOn: Repository
						    Properties:
						      BucketName: Not_A_Bucket!
						"""));
				String status = null;
				for (int i = 0; (i < 100) && !"ROLLBACK_COMPLETE".equals(status); i++) {
					Thread.sleep(100);
					status = cloudFormation.describeStacks((request) -> request.stackName(stack)).stacks().get(0)
							.stackStatusAsString();
				}
				assertEquals("ROLLBACK_COMPLETE", status);

				// Made again, using the repository kept
				deployer.ensureOperations("1.0.0", IMAGES);
				assertTrue(progress.contains("Removing " + stack + ", which failed to be created"),
						progress.toString());
				assertFalse(progress.contains("Creating the repository " + application), progress.toString());
				assertEquals(Operations.Status.current, deployer.operationsStatus());

			} finally {
				cloudFormation.deleteStack((request) -> request.stackName(stack));
				Thread.sleep(2000);
				try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
					codeCommit.deleteRepository((request) -> request.repositoryName(application));
				}
			}
		}
	}

	@UsesAwsEmulatorTest
	public void investigateRole(@TempDir Path directory) throws Exception {
		List<String> progress = new ArrayList<>();
		Deployer deployer = new Deployer(new Deployer.Configuration(directory, "investigate-test", Region.US_EAST_1,
				DeployerTest.emulatorAccess(emulator)).progress(progress::add));
		try (IamClient iam = emulator.client(IamClient.builder())) {
			try {
				String arn = deployer.ensureInvestigateRole();
				assertTrue(arn.endsWith(":role/" + Operations.INVESTIGATE_ROLE), arn);
				assertTrue(progress.contains("Creating " + Operations.INVESTIGATE_ROLE), progress.toString());
				software.amazon.awssdk.services.iam.model.Role role = iam
						.getRole((request) -> request.roleName(Operations.INVESTIGATE_ROLE)).role();
				assertEquals(3600, role.maxSessionDuration());
				assertTrue(java.net.URLDecoder.decode(role.assumeRolePolicyDocument(), "UTF-8")
						.contains(":root"), "Taken from the person's sign in");

				// Reads everything, but the data and secrets
				assertEquals(List.of(Operations.READ_ONLY_POLICY),
						iam.listAttachedRolePolicies((request) -> request.roleName(Operations.INVESTIGATE_ROLE))
								.attachedPolicies().stream().map((policy) -> policy.policyArn()).toList());
				String denied = java.net.URLDecoder.decode(iam.getRolePolicy(
						(request) -> request.roleName(Operations.INVESTIGATE_ROLE).policyName("no-data"))
						.policyDocument(), "UTF-8");
				for (String action : List.of("s3:GetObject", "dynamodb:Scan", "ssm:GetParameter",
						"secretsmanager:GetSecretValue", "kms:Decrypt", "cognito-idp:ListUsers")) {
					assertTrue(denied.contains("\"" + action + "\""), action + " denied: " + denied);
				}
				assertTrue(denied.contains("\"Deny\""), denied);

				// Again, brought up to date
				progress.clear();
				assertEquals(arn, deployer.ensureInvestigateRole());
				assertTrue(progress.contains("Updating " + Operations.INVESTIGATE_ROLE), progress.toString());
			} finally {
				iam.detachRolePolicy((request) -> request.roleName(Operations.INVESTIGATE_ROLE)
						.policyArn(Operations.READ_ONLY_POLICY));
				iam.deleteRolePolicy((request) -> request.roleName(Operations.INVESTIGATE_ROLE).policyName("no-data"));
				iam.deleteRole((request) -> request.roleName(Operations.INVESTIGATE_ROLE));
			}
		}
	}

	/**
	 * What the build calls, so its role must allow each. AWS Emulator refuses
	 * nothing, so one missing is otherwise found only as a real release fails.
	 */
	@Test
	public void buildMayMakeEveryCallItMakes() {
		String template = Operations.template();
		int start = template.indexOf("\n  BuildRole:");
		String role = template.substring(start, template.indexOf("\n  Deploy:", start));
		for (String action : List.of("cloudformation:DescribeStacks", "cloudformation:GetTemplate",
				"cloudformation:DescribeStackEvents", "cloudformation:DescribeChangeSet",
				"cloudformation:CreateChangeSet", "cloudformation:ExecuteChangeSet", "cloudformation:DeleteChangeSet",
				"cloudformation:DeleteStack", "s3:PutObject", "s3:GetObject", "s3:ListBucket", "s3:PutBucketCORS",
				"s3:AbortMultipartUpload", "ssm:GetParameter", "ssm:PutParameter", "ssm:GetParametersByPath",
				"ssm:DeleteParameter", "cognito-idp:SetUserPoolMfaConfig", "cognito-idp:DescribeUserPoolClient",
				"cognito-idp:DescribeIdentityProvider", "cognito-idp:UpdateIdentityProvider",
				"cognito-idp:ListUsersInGroup", "ses:GetEmailIdentity", "ses:CreateEmailIdentity",
				"ses:PutAccountSuppressionAttributes", "dsql:DbConnectAdmin")) {
			assertTrue(java.util.regex.Pattern.compile("[\\s\\[]" + action + "[\\s,\\]]").matcher(role).find(),
					action + " is not allowed");
		}
	}

	@UsesAwsEmulatorTest
	public void olderIsUpgraded(@TempDir Path directory) throws Exception {
		String application = "operations-older";
		List<String> progress = new ArrayList<>();
		Deployer deployer = new Deployer(new Deployer.Configuration(directory, application, Region.US_EAST_1,
				DeployerTest.emulatorAccess(emulator)).progress(progress::add)
				.timing(Duration.ofMillis(100), Duration.ofMinutes(2)));

		// As made before the build could read what is deployed
		String older = Operations.template()
				.replace("    Value: \"" + Operations.VERSION + "\"\n",
						"    Value: \"" + (Operations.VERSION - 1) + "\"\n")
				.replace("                  - cloudformation:GetTemplate\n", "");
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder());
				IamClient iam = emulator.client(IamClient.builder());
				CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
			cloudFormation.createStack((request) -> request.stackName(application + "-operations").templateBody(older)
					.capabilities(software.amazon.awssdk.services.cloudformation.model.Capability.CAPABILITY_NAMED_IAM)
					.parameters(
							software.amazon.awssdk.services.cloudformation.model.Parameter.builder()
									.parameterKey("Application").parameterValue(application).build(),
							software.amazon.awssdk.services.cloudformation.model.Parameter.builder()
									.parameterKey("ImageRepository").parameterValue(IMAGES).build(),
							software.amazon.awssdk.services.cloudformation.model.Parameter.builder()
									.parameterKey("DeployImage").parameterValue(IMAGES + ":1.0.0").build()));
			cloudFormation.waiter()
					.waitUntilStackCreateComplete((request) -> request.stackName(application + "-operations"));
			try {
				assertEquals(Operations.Status.older, deployer.operationsStatus());
				String role = cloudFormation
						.describeStackResource((request) -> request.stackName(application + "-operations")
								.logicalResourceId("BuildRole"))
						.stackResourceDetail().physicalResourceId();
				deployer.ensureOperations("1.0.0", IMAGES);
				assertTrue(progress.contains("Updating " + application + "-operations"), progress.toString());
				assertEquals(Operations.Status.current, deployer.operationsStatus());
				assertTrue(iam.getRolePolicy((request) -> request.roleName(role).policyName("build")).policyDocument()
						.contains("GetTemplate"), "The same role, now allowed");
			} finally {
				cloudFormation.deleteStack((request) -> request.stackName(application + "-operations"));
				Thread.sleep(2000);
				codeCommit.deleteRepository((request) -> request.repositoryName(application));
			}
		}
	}

	@UsesAwsEmulatorTest
	public void newerNeverChanged(@TempDir Path directory) throws Exception {
		Deployer deployer = new Deployer(new Deployer.Configuration(directory, "operations-newer", Region.US_EAST_1,
				DeployerTest.emulatorAccess(emulator)).timing(Duration.ofMillis(100), Duration.ofMinutes(2)));
		String newer = Operations.template().replace("    Value: \"" + Operations.VERSION + "\"\n",
				"    Value: \"" + (Operations.VERSION + 1) + "\"\n");
		try (CloudFormationClient cloudFormation = emulator.client(CloudFormationClient.builder())) {
			cloudFormation.createStack((request) -> request.stackName("operations-newer-operations").templateBody(newer)
					.capabilities(software.amazon.awssdk.services.cloudformation.model.Capability.CAPABILITY_NAMED_IAM)
					.parameters(
							software.amazon.awssdk.services.cloudformation.model.Parameter.builder()
									.parameterKey("Application").parameterValue("operations-newer").build(),
							software.amazon.awssdk.services.cloudformation.model.Parameter.builder()
									.parameterKey("ImageRepository").parameterValue(IMAGES).build(),
							software.amazon.awssdk.services.cloudformation.model.Parameter.builder()
									.parameterKey("DeployImage").parameterValue(IMAGES + ":2.0.0").build()));
			cloudFormation.waiter().waitUntilStackCreateComplete((request) -> request.stackName("operations-newer-operations"));
			try {
				assertEquals(Operations.Status.newer, deployer.operationsStatus());
				IllegalStateException failure = assertThrows(IllegalStateException.class,
						() -> deployer.ensureOperations("1.0.0", IMAGES));
				assertTrue(failure.getMessage().contains("newer OfficeBuild"), failure.getMessage());
			} finally {
				cloudFormation.deleteStack((request) -> request.stackName("operations-newer-operations"));
				Thread.sleep(2000);
				try (CodeCommitClient codeCommit = emulator.client(CodeCommitClient.builder())) {
					codeCommit.deleteRepository((request) -> request.repositoryName("operations-newer"));
				}
			}
		}
	}

}
