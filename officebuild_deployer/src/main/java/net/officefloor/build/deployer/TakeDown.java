package net.officefloor.build.deployer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.FrontDoor;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResourceSummary;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.codecommit.CodeCommitClient;
import software.amazon.awssdk.services.codecommit.model.RepositoryDoesNotExistException;
import software.amazon.awssdk.services.dsql.DsqlClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;

/**
 * <p>
 * Takes an application down from its AWS account, so it can be released again
 * from a clean start: its stacks, in the order they depend on each other, the
 * buckets they hold, emptied first, its release pipeline, and what they leave
 * behind, buckets, tables, log groups and roles named after the application.
 * The code's CodeCommit repository only when asked.
 * <p>
 * It is best effort. It finds only what OfficeBuild makes, by the names it
 * gives them now, so what was changed or added by hand in AWS, or named another
 * way by an older version, may be left. Never offered to the AI: a person runs
 * it, and checks AWS themselves after.
 * <p>
 * Nothing is removed unless confirmed with the application's name. Without it,
 * only what would be removed is found.
 *
 * @author Daniel Sagenschneider
 */
public class TakeDown {

	/**
	 * Status of taking down, as a finite answer.
	 */
	public enum Status {

		/**
		 * Everything found was removed.
		 */
		REMOVED("removed"),

		/**
		 * The stacks were removed, but some of what they left was not.
		 */
		PARTLY_REMOVED("partly_removed"),

		/**
		 * Not confirmed, so only found what would be removed.
		 */
		CONFIRM_NEEDED("confirm_needed"),

		/**
		 * Nothing is named after the application.
		 */
		NOTHING_FOUND("nothing_found"),

		/**
		 * A stack could not be removed, so those after it were left.
		 */
		STACK_NOT_REMOVED("stack_not_removed");

		private final String value;

		private Status(String value) {
			this.value = value;
		}

		/**
		 * Obtains the value in the answer.
		 *
		 * @return Value in the answer.
		 */
		public String getValue() {
			return this.value;
		}
	}

	/**
	 * Something of the application in AWS.
	 *
	 * @param kind   Kind: <code>stack</code>, <code>repository</code>,
	 *               <code>bucket</code>, <code>table</code>,
	 *               <code>log_group</code>, <code>role</code>,
	 *               <code>secret</code>, <code>firewall</code>,
	 *               <code>certificate</code> or <code>plan</code>.
	 * @param name   Name.
	 * @param region Region, or <code>null</code> for IAM and S3, which are
	 *               global.
	 * @param reason Why it was not removed, AWS's own words, or
	 *               <code>null</code>.
	 */
	public record Part(String kind, String name, String region, String reason) {

		Part(String kind, String name, String region) {
			this(kind, name, region, null);
		}

		Part failed(String reason) {
			return new Part(this.kind, this.name, this.region, reason);
		}
	}

	/**
	 * Result of taking down.
	 *
	 * @param status Status.
	 * @param found  What was found, removed if confirmed.
	 * @param left   What was left, each with its reason.
	 */
	public record Result(Status status, List<Part> found, List<Part> left) {
	}

	/**
	 * Name of the role each stack is removed as.
	 *
	 * @param application Name of the application.
	 * @return Name of the role.
	 */
	public static String cleanupRoleName(String application) {
		return "cleanup-" + application;
	}

	private static final String ADMINISTRATOR_POLICY = "arn:aws:iam::aws:policy/AdministratorAccess";

	private final String application;

	private final Region region;

	private final AwsAccess access;

	private final Consumer<String> progress;

	private Path deployment = null;

	private boolean isDeleteRepository = false;

	/**
	 * Parts of <code>us-east-1</code> made without a stack, given in tests, as
	 * AWS Emulator has none of them.
	 */
	private EdgeParts edgeParts = null;

	private Duration roleWait = Duration.ofSeconds(15);

	private Duration pollInterval = Duration.ofSeconds(5);

	private Duration stackTimeout = Duration.ofMinutes(90);

	/**
	 * Instantiate.
	 *
	 * @param application Name of the application.
	 * @param region      Region of the application.
	 * @param access      {@link AwsAccess}.
	 * @param progress    Receives what is being done.
	 */
	public TakeDown(String application, Region region, AwsAccess access, Consumer<String> progress) {
		this.application = application;
		this.region = region;
		this.access = access;
		this.progress = progress;
	}

	/**
	 * Specifies the deployment written on this computer, whose declared secrets
	 * are removed too. Without it, no secret is removed, as the account's
	 * applications share where secrets are kept.
	 *
	 * @param deployment Directory of the deployment, or <code>null</code>.
	 * @return <code>this</code>.
	 */
	public TakeDown deployment(Path deployment) {
		this.deployment = deployment;
		return this;
	}

	/**
	 * Specifies whether the code's repository is deleted too.
	 *
	 * @param isDeleteRepository Whether the repository is deleted.
	 * @return <code>this</code>.
	 */
	public TakeDown deleteRepository(boolean isDeleteRepository) {
		this.isDeleteRepository = isDeleteRepository;
		return this;
	}

	/**
	 * Specifies the waits, shorter in tests.
	 *
	 * @param roleWait     Wait for the new role to be usable.
	 * @param pollInterval Between checks of a stack.
	 * @param stackTimeout Longest wait for a stack to be removed.
	 * @return <code>this</code>.
	 */
	public TakeDown waits(Duration roleWait, Duration pollInterval, Duration stackTimeout) {
		this.roleWait = roleWait;
		this.pollInterval = pollInterval;
		this.stackTimeout = stackTimeout;
		return this;
	}

	TakeDown edgeParts(EdgeParts edgeParts) {
		this.edgeParts = edgeParts;
		return this;
	}

	/**
	 * Obtains the parts of <code>us-east-1</code> made without a stack, unless the
	 * application's stacks are there.
	 */
	private EdgeParts edgeParts() {
		if ((this.edgeParts == null) && this.access.getEndpoint().isEmpty()
				&& !Deployer.isEdgeStack(this.access, this.application)) {
			this.edgeParts = EdgeParts.of(this.access, this.progress, this.pollInterval, this.stackTimeout);
		}
		return this.edgeParts;
	}

	/**
	 * Finds what is named after the application, then removes it if confirmed.
	 *
	 * @param confirm The application's name, typed by the person, to remove,
	 *                or <code>null</code> to only find.
	 * @return {@link Result}.
	 * @throws Exception If fails to reach AWS.
	 */
	public Result run(String confirm) throws Exception {

		// What there is
		List<Part> found = this.find();
		if (found.isEmpty()) {
			return new Result(Status.NOTHING_FOUND, found, List.of());
		}
		if (!this.application.equals(confirm)) {
			return new Result(Status.CONFIRM_NEEDED, found, List.of());
		}

		// The plan first, as a distribution on one can not be removed
		for (Part part : found) {
			if (EdgeParts.PLAN.equals(part.kind())) {
				try {
					this.edgeParts.remove(part);
				} catch (Exception ex) {
					return new Result(Status.STACK_NOT_REMOVED, found, List.of(part.failed(ex.getMessage())));
				}
			}
		}

		// Remove the stacks, as a role of its own
		String role = this.makeRole();
		try {
			for (Part stack : found) {
				if ("stack".equals(stack.kind())) {
					Part failed = this.removeStack(stack, role);
					if (failed != null) {
						return new Result(Status.STACK_NOT_REMOVED, found, List.of(failed));
					}
				}
			}
		} finally {
			this.removeRole(role);
		}

		// Then the rest found, and what the stacks left
		List<Part> rest = new ArrayList<>(found.stream().filter((part) -> !"stack".equals(part.kind())
				&& !EdgeParts.PLAN.equals(part.kind())).toList());
		rest.addAll(this.findLeft(found));
		List<Part> left = new ArrayList<>();
		for (Part part : rest) {
			try {
				this.remove(part);
			} catch (Exception ex) {
				left.add(part.failed(ex.getMessage()));
			}
		}
		return new Result(left.isEmpty() ? Status.REMOVED : Status.PARTLY_REMOVED, found, left);
	}

	/*
	 * ============================ Finding ==============================
	 */

	/**
	 * Finds what is named after the application, stacks first in the order
	 * removed.
	 */
	private List<Part> find() throws Exception {
		List<Part> found = new ArrayList<>();

		// Stacks, in the order removed: the plan and alarm first, as they use the
		// distribution, then the application, its code, its firewall, then its
		// release pipeline and the older stack that kept its repository
		String edge = CloudFormationTemplate.US_EAST_1;
		String[][] stacks = { { edge, Deployer.stackName(this.application, FrontDoor.EDGE_LAST_STACK) },
				{ this.region.id(), this.application }, { this.region.id(), Deployer.codeStackName(this.application) },
				{ edge, Deployer.stackName(this.application, FrontDoor.EDGE_FIRST_STACK) },
				{ this.region.id(), Operations.stackName(this.application) },
				{ this.region.id(), this.application + "-repository" } };
		for (String[] stack : stacks) {
			try (CloudFormationClient cloudFormation = this.client(CloudFormationClient.builder(), Region.of(stack[0]))) {
				software.amazon.awssdk.services.cloudformation.model.Stack existing = Deployer.describe(cloudFormation,
						stack[1]);
				if ((existing != null) && !"DELETE_COMPLETE".equals(existing.stackStatusAsString())) {
					found.add(new Part("stack", stack[1], stack[0]));
				}
			} catch (CloudFormationException ex) {
				if (!edge.equals(stack[0]) || !EdgeParts.isRefusedByOrganisation(ex)) {
					throw ex;
				}
				// No stack can be there
			}
		}

		// What is there in place of the stacks
		EdgeParts edgeParts = this.edgeParts();
		if (edgeParts != null) {
			found.addAll(edgeParts.find(this.application));
		}

		// The code's repository, only if asked
		if (this.isDeleteRepository) {
			try (CodeCommitClient codeCommit = this.client(CodeCommitClient.builder(), this.region)) {
				codeCommit.getRepository((request) -> request.repositoryName(this.application));
				found.add(new Part("repository", this.application, this.region.id()));
			} catch (RepositoryDoesNotExistException ex) {
				// None
			}
		}

		// The secrets declared by a deployment from this computer
		if ((this.deployment != null)
				&& Files.isRegularFile(this.deployment.resolve(ApplicationAssembly.MANIFEST_FILE))) {
			Manifest manifest = Manifest.read(this.deployment, this.application);
			try (SsmClient ssm = this.client(SsmClient.builder(), this.region)) {
				for (Manifest.Secret secret : manifest.secrets) {
					String name = manifest.parameterName(secret.name);
					try {
						// Only those still kept, so once removed nothing is found
						ssm.getParameter((request) -> request.name(name));
						found.add(new Part("secret", name, this.region.id()));
					} catch (ParameterNotFoundException ex) {
						// Already removed
					}
				}
			}
		}

		// Whatever else is named after the application
		found.addAll(this.findLeft(found));
		return found;
	}

	/**
	 * Finds buckets, tables, log groups and roles named after the application,
	 * that are not already listed.
	 */
	private List<Part> findLeft(List<Part> listed) {
		List<Part> parts = new ArrayList<>();
		String prefix = this.application + "-";
		try (S3Client s3 = this.s3()) {
			s3.listBuckets().buckets().stream().map((bucket) -> bucket.name()).filter((name) -> name.startsWith(prefix))
					.forEach((name) -> parts.add(new Part("bucket", name, null)));
		}
		try (DynamoDbClient dynamo = this.client(DynamoDbClient.builder(), this.region)) {
			dynamo.listTablesPaginator().tableNames().stream()
					.filter((name) -> name.equals(this.application) || name.startsWith(prefix))
					.forEach((name) -> parts.add(new Part("table", name, this.region.id())));
		}
		Pattern logGroup = Pattern.compile("(^|/)" + Pattern.quote(this.application) + "(-|$)");
		for (String logRegion : new java.util.LinkedHashSet<>(
				List.of(this.region.id(), CloudFormationTemplate.US_EAST_1))) {
			try (CloudWatchLogsClient logs = this.client(CloudWatchLogsClient.builder(), Region.of(logRegion))) {
				logs.describeLogGroupsPaginator((request) -> {
				}).logGroups().stream().map((group) -> group.logGroupName())
						.filter((name) -> logGroup.matcher(name).find())
						.forEach((name) -> parts.add(new Part("log_group", name, logRegion)));
			}
		}
		try (IamClient iam = this.client(IamClient.builder(), Region.AWS_GLOBAL)) {
			iam.listRolesPaginator().roles().stream().map((role) -> role.roleName())
					.filter((name) -> name.startsWith(prefix))
					.forEach((name) -> parts.add(new Part("role", name, null)));
		}
		parts.removeIf((part) -> listed.stream()
				.anyMatch((other) -> other.kind().equals(part.kind()) && other.name().equals(part.name())));

		// Never another application's, whose name starts with this one's
		List<String> others = this.otherApplications();
		parts.removeIf((part) -> {
			String name = part.name().substring(part.name().lastIndexOf('/') + 1);
			return others.stream().anyMatch((other) -> name.equals(other) || name.startsWith(other + "-"));
		});
		return parts;
	}

	/**
	 * Finds the other applications whose names start with this one's, by their
	 * stacks, such as <code>shop-admin</code> beside <code>shop</code>.
	 */
	private List<String> otherApplications() {
		String prefix = this.application + "-";
		java.util.Set<String> own = new java.util.HashSet<>(List.of(this.application,
				Deployer.stackName(this.application, FrontDoor.EDGE_LAST_STACK),
				Deployer.codeStackName(this.application),
				Deployer.stackName(this.application, FrontDoor.EDGE_FIRST_STACK),
				Operations.stackName(this.application), this.application + "-repository"));
		java.util.Set<String> others = new java.util.TreeSet<>();
		for (String stackRegion : new java.util.LinkedHashSet<>(
				List.of(this.region.id(), CloudFormationTemplate.US_EAST_1))) {
			try (CloudFormationClient cloudFormation = this.client(CloudFormationClient.builder(),
					Region.of(stackRegion))) {
				cloudFormation.listStacksPaginator().stackSummaries().stream()
						.filter((summary) -> !"DELETE_COMPLETE".equals(summary.stackStatusAsString()))
						.map((summary) -> summary.stackName())
						.filter((name) -> name.startsWith(prefix) && !own.contains(name)).forEach((name) -> {
							for (String suffix : STACK_SUFFIXES) {
								if (name.endsWith(suffix)) {
									name = name.substring(0, name.length() - suffix.length());
									break;
								}
							}
							others.add(name);
						});
			} catch (CloudFormationException ex) {
				if (!CloudFormationTemplate.US_EAST_1.equals(stackRegion) || !EdgeParts.isRefusedByOrganisation(ex)) {
					throw ex;
				}
				// No stack can be there
			}
		}
		return new ArrayList<>(others);
	}

	/**
	 * Endings of an application's stacks beside its main stack.
	 */
	private static final List<String> STACK_SUFFIXES = List.of("-edgelast", "-edgefirst", "-code", "-operations",
			"-repository");

	/*
	 * ============================ Removing ==============================
	 */

	private String makeRole() throws InterruptedException {
		String name = cleanupRoleName(this.application);
		try (IamClient iam = this.client(IamClient.builder(), Region.AWS_GLOBAL)) {
			String arn;
			try {
				arn = iam.getRole((request) -> request.roleName(name)).role().arn();
			} catch (NoSuchEntityException ex) {
				arn = iam.createRole((request) -> request.roleName(name)
						.description("Removes the stacks of " + this.application + ", made by officebuild:destroy")
						.assumeRolePolicyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
								+ "\"Principal\":{\"Service\":\"cloudformation.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}"))
						.role().arn();
			}
			iam.attachRolePolicy((request) -> request.roleName(name).policyArn(ADMINISTRATOR_POLICY));
			this.progress.accept("Waiting for the role " + name + " to be ready");
			Thread.sleep(this.roleWait.toMillis());
			return arn;
		}
	}

	private void removeRole(String arn) {
		String name = cleanupRoleName(this.application);
		try (IamClient iam = this.client(IamClient.builder(), Region.AWS_GLOBAL)) {
			try {
				iam.detachRolePolicy((request) -> request.roleName(name).policyArn(ADMINISTRATOR_POLICY));
			} catch (NoSuchEntityException ex) {
				// Already detached
			}
			iam.deleteRole((request) -> request.roleName(name));
		} catch (RuntimeException ex) {
			this.progress.accept("Could not remove the role " + name + ": " + ex.getMessage());
		}
	}

	/**
	 * Removes a stack, emptying its buckets and turning off its database's
	 * deletion protection first.
	 *
	 * @return The stack, with why it was not removed, or <code>null</code> once
	 *         removed.
	 */
	private Part removeStack(Part stack, String role) throws Exception {
		Region stackRegion = Region.of(stack.region());
		try (CloudFormationClient cloudFormation = this.client(CloudFormationClient.builder(), stackRegion)) {
			String name = stack.name();

			// What would stop the stack being removed
			List<StackResourceSummary> resources = new ArrayList<>();
			cloudFormation.listStackResourcesPaginator((request) -> request.stackName(name)).stackResourceSummaries()
					.forEach(resources::add);
			for (StackResourceSummary resource : resources) {
				if ((resource.physicalResourceId() == null) || "DELETE_COMPLETE".equals(resource.resourceStatusAsString())) {
					continue;
				}
				switch (resource.resourceType()) {
				case "AWS::S3::Bucket" -> this.emptyBucket(resource.physicalResourceId());
				case "AWS::DSQL::Cluster" -> {
					try (DsqlClient dsql = this.client(DsqlClient.builder(), stackRegion)) {
						this.progress.accept("Turning off deletion protection of the database");
						dsql.updateCluster((request) -> request.identifier(resource.physicalResourceId())
								.deletionProtectionEnabled(false));
					}
				}
				default -> {
					// Nothing to do first
				}
				}
			}

			// Remove, then wait
			this.progress.accept("Removing " + name + " in " + stack.region());
			Instant start = Instant.now();
			cloudFormation.deleteStack((request) -> request.stackName(name).roleARN(role));
			Instant end = start.plus(this.stackTimeout);
			while (Instant.now().isBefore(end)) {
				software.amazon.awssdk.services.cloudformation.model.Stack current = Deployer.describe(cloudFormation,
						name);
				String status = (current == null) ? "DELETE_COMPLETE" : current.stackStatusAsString();
				if ("DELETE_COMPLETE".equals(status)) {
					this.progress.accept("Removed " + name);
					return null;
				}
				if (status.endsWith("_FAILED") || status.endsWith("_COMPLETE")) {
					return stack.failed(this.failures(cloudFormation, name, start));
				}
				Thread.sleep(this.pollInterval.toMillis());
			}
			return stack.failed("Still being removed after " + this.stackTimeout.toMinutes()
					+ " minutes. Its Events in CloudFormation, in " + stack.region() + ", say why");
		}
	}

	/**
	 * Obtains AWS's reasons the stack's resources were not removed.
	 */
	private String failures(CloudFormationClient cloudFormation, String name, Instant since) {
		List<String> reasons = new ArrayList<>();
		for (StackEvent event : cloudFormation.describeStackEvents((request) -> request.stackName(name))
				.stackEvents()) {
			if ((event.timestamp() != null) && event.timestamp().isBefore(since.minusSeconds(5))) {
				break;
			}
			if ("DELETE_FAILED".equals(event.resourceStatusAsString()) && !name.equals(event.logicalResourceId())
					&& (reasons.size() < 5)) {
				reasons.add(event.logicalResourceId() + " (" + event.resourceType() + "): "
						+ event.resourceStatusReason());
			}
		}
		return reasons.isEmpty() ? "Its Events in CloudFormation say why" : String.join("; ", reasons);
	}

	/**
	 * Removes what a stack left, or a secret or the repository.
	 */
	private void remove(Part part) throws Exception {
		switch (part.kind()) {
		case EdgeParts.FIREWALL, EdgeParts.CERTIFICATE -> this.edgeParts.remove(part);
		case "repository" -> {
			try (CodeCommitClient codeCommit = this.client(CodeCommitClient.builder(), this.region)) {
				this.progress.accept("Removing the code's repository " + part.name());
				codeCommit.deleteRepository((request) -> request.repositoryName(part.name()));
			}
		}
		case "secret" -> {
			try (SsmClient ssm = this.client(SsmClient.builder(), this.region)) {
				this.progress.accept("Removing the secret " + part.name());
				ssm.deleteParameter((request) -> request.name(part.name()));
			} catch (ParameterNotFoundException ex) {
				// Already removed
			}
		}
		case "bucket" -> {
			this.emptyBucket(part.name());
			try (S3Client s3 = this.s3()) {
				this.progress.accept("Removing the bucket " + part.name());
				s3.deleteBucket((request) -> request.bucket(part.name()));
			} catch (NoSuchBucketException ex) {
				// Already removed
			}
		}
		case "table" -> {
			try (DynamoDbClient dynamo = this.client(DynamoDbClient.builder(), this.region)) {
				this.progress.accept("Removing the table " + part.name());
				if (Boolean.TRUE.equals(dynamo.describeTable((request) -> request.tableName(part.name())).table()
						.deletionProtectionEnabled())) {
					dynamo.updateTable((request) -> request.tableName(part.name()).deletionProtectionEnabled(false));
					dynamo.waiter().waitUntilTableExists((request) -> request.tableName(part.name()));
				}
				dynamo.deleteTable((request) -> request.tableName(part.name()));
				dynamo.waiter().waitUntilTableNotExists((request) -> request.tableName(part.name()));
			} catch (software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException ex) {
				// Already removed
			}
		}
		case "log_group" -> {
			try (CloudWatchLogsClient logs = this.client(CloudWatchLogsClient.builder(), Region.of(part.region()))) {
				this.progress.accept("Removing the log group " + part.name() + " in " + part.region());
				logs.deleteLogGroup((request) -> request.logGroupName(part.name()));
			} catch (software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException ex) {
				// Already removed
			}
		}
		case "role" -> {
			try (IamClient iam = this.client(IamClient.builder(), Region.AWS_GLOBAL)) {
				this.progress.accept("Removing the role " + part.name());
				for (var policy : iam.listAttachedRolePolicies((request) -> request.roleName(part.name()))
						.attachedPolicies()) {
					iam.detachRolePolicy((request) -> request.roleName(part.name()).policyArn(policy.policyArn()));
				}
				for (String policy : iam.listRolePolicies((request) -> request.roleName(part.name())).policyNames()) {
					iam.deleteRolePolicy((request) -> request.roleName(part.name()).policyName(policy));
				}
				iam.deleteRole((request) -> request.roleName(part.name()));
			} catch (NoSuchEntityException ex) {
				// Already removed
			}
		}
		default -> throw new IllegalStateException("Unknown part " + part.kind());
		}
	}

	private void emptyBucket(String bucket) {
		try (S3Client s3 = this.s3()) {
			this.progress.accept("Emptying the bucket " + bucket);
			while (true) {
				List<ObjectIdentifier> objects = new ArrayList<>();
				s3.listObjectVersionsPaginator((request) -> request.bucket(bucket)).forEach((page) -> {
					page.versions().forEach((version) -> objects.add(
							ObjectIdentifier.builder().key(version.key()).versionId(version.versionId()).build()));
					page.deleteMarkers().forEach((marker) -> objects
							.add(ObjectIdentifier.builder().key(marker.key()).versionId(marker.versionId()).build()));
				});
				if (objects.isEmpty()) {
					return;
				}
				for (int start = 0; start < objects.size(); start += 1000) {
					List<ObjectIdentifier> batch = objects.subList(start, Math.min(start + 1000, objects.size()));
					s3.deleteObjects((request) -> request.bucket(bucket).delete((delete) -> delete.objects(batch)));
				}
			}
		} catch (NoSuchBucketException ex) {
			// Already removed
		}
	}

	/*
	 * ============================ Clients ==============================
	 */

	private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C client(B builder, Region region) {
		return this.access.configure(builder, region).build();
	}

	private S3Client s3() {
		boolean isEmulator = this.access.getEndpoint().isPresent();
		return this.client(S3Client.builder().forcePathStyle(isEmulator).crossRegionAccessEnabled(!isEmulator),
				this.region);
	}

}
