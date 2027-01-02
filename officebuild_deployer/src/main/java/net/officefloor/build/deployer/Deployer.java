package net.officefloor.build.deployer;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import net.officefloor.cloud.cloudformation.AfterDeploymentAsk;
import net.officefloor.cloud.cloudformation.AfterDeploymentContext;
import net.officefloor.cloud.cloudformation.AfterDeploymentWork;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.FrontDoor;
import net.officefloor.cloud.cloudformation.Seed;
import net.officefloor.cloud.cloudformation.SessionLookup;
import net.officefloor.cloud.cloudformation.SessionLookupType;
import net.officefloor.cloud.cloudformation.Upload;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetStatus;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.DescribeChangeSetResponse;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Parameter;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.StackResourceSummary;
import software.amazon.awssdk.services.cloudformation.model.TemplateStage;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.OutputLogEvent;
import software.amazon.awssdk.services.codebuild.CodeBuildClient;
import software.amazon.awssdk.services.codecommit.CodeCommitClient;
import software.amazon.awssdk.services.codebuild.model.Build;
import software.amazon.awssdk.services.codebuild.model.LogsLocation;
import software.amazon.awssdk.services.codepipeline.CodePipelineClient;
import software.amazon.awssdk.services.codepipeline.CodePipelineClientBuilder;
import software.amazon.awssdk.services.codepipeline.model.ActionExecutionDetail;
import software.amazon.awssdk.services.codepipeline.model.ActionExecutionStatus;
import software.amazon.awssdk.services.codepipeline.model.PipelineExecutionSummary;
import software.amazon.awssdk.services.codepipeline.model.SourceRevisionType;
import software.amazon.awssdk.services.dsql.DsqlClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import software.amazon.awssdk.services.ssm.model.ParameterType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * <p>
 * Deploys an application into an AWS account from the files the key command,
 * <code>officebuild:assemble</code>, writes, and removes it again.
 * <p>
 * Plain CloudFormation, through change sets, from Java. No SAM, CDK or AWS
 * command line. Secrets go to Parameter Store and are never logged.
 *
 * @author Daniel Sagenschneider
 */
public class Deployer {

	/**
	 * Largest template sent in the request. Larger ones are uploaded first.
	 */
	private static final int MAX_TEMPLATE_BODY = 51_200;

	/**
	 * Key of the code stack's output naming its bucket.
	 */
	static final String CODE_BUCKET_OUTPUT = "CodeBucketName";

	private static final SecureRandom RANDOM = new SecureRandom();

	/**
	 * Given in place of a parameter's value for a random secret the stack keeps,
	 * made only once. Compared by identity, so no value is taken for it.
	 */
	private static final String GENERATED = new String("generated");

	/**
	 * What to deploy, and where.
	 */
	public static class Configuration {

		private final Path deployment;

		private final String application;

		private final Region region;

		private final AwsAccess access;

		private final Map<String, Path> artifacts = new HashMap<>();

		private Function<String, Optional<String>> providedSecrets = (name) -> Optional.empty();

		private Function<AfterDeploymentAsk, Optional<String>> answers = (ask) -> Optional.empty();

		private Consumer<String> progress = (message) -> {
		};

		private String deployRole = null;

		private String permissionsBoundary = null;

		/**
		 * Address the application is served at on AWS Emulator, or
		 * <code>null</code> when it is not served.
		 */
		private String emulatorAddress = null;

		/**
		 * Address of CodePipeline, or <code>null</code> for AWS's.
		 */
		private URI pipelineEndpoint = null;

		/**
		 * Parts of <code>us-east-1</code> to use without looking for stacks there,
		 * given in tests, as AWS Emulator has none of them.
		 */
		private EdgeParts edgeParts = null;

		private Duration pollInterval = Duration.ofSeconds(5);

		private Duration stackTimeout = Duration.ofMinutes(60);

		/**
		 * Instantiate.
		 *
		 * @param deployment  Directory the key command wrote the deployment to.
		 * @param application Name of the application, naming its stacks: lower case
		 *                    letters, digits and hyphens, starting with a letter.
		 * @param region      Region of the application. Stacks of
		 *                    <code>us-east-1</code> go there.
		 * @param access      {@link AwsAccess}.
		 */
		public Configuration(Path deployment, String application, Region region, AwsAccess access) {
			if ((application == null) || !application.matches("[a-z][a-z0-9-]{0,39}")) {
				throw new IllegalArgumentException("Application name must be lower case letters, digits and hyphens,"
						+ " starting with a letter, at most 40: " + application);
			}
			this.deployment = deployment;
			this.application = application;
			this.region = region;
			this.access = access;
		}

		/**
		 * Gives a component's built artifact: the code archive of a function, or
		 * the folder of a front end's files.
		 *
		 * @param component Name of the component.
		 * @param artifact  Path of the artifact.
		 * @return <code>this</code>.
		 */
		public Configuration artifact(String component, Path artifact) {
			this.artifacts.put(component, artifact);
			return this;
		}

		/**
		 * Gives the secrets the application needs provided, such as a provider's
		 * app secret. Never logged.
		 *
		 * @param providedSecrets Obtains a secret's value by its name.
		 * @return <code>this</code>.
		 */
		public Configuration providedSecrets(Function<String, Optional<String>> providedSecrets) {
			this.providedSecrets = providedSecrets;
			return this;
		}

		/**
		 * Gives the person's answers to what the work after deployment asks, such
		 * as the first administrator's password. Held in memory only, never saved
		 * or logged.
		 *
		 * @param answers Obtains the answer to an {@link AfterDeploymentAsk}, or
		 *                empty when the person gives none.
		 * @return <code>this</code>.
		 */
		public Configuration answers(Function<AfterDeploymentAsk, Optional<String>> answers) {
			this.answers = answers;
			return this;
		}

		/**
		 * Receives what the deployer is doing, to show the person.
		 *
		 * @param progress Receives each step.
		 * @return <code>this</code>.
		 */
		public Configuration progress(Consumer<String> progress) {
			this.progress = progress;
			return this;
		}

		/**
		 * Gives the role CloudFormation takes to make the application's resources,
		 * so the caller needs only to pass it, not the rights to make them, as the
		 * release pipeline's build does. The caller's own rights when not given.
		 *
		 * @param deployRole ARN of the role, or <code>null</code> for the
		 *                   caller's own rights.
		 * @return <code>this</code>.
		 */
		public Configuration deployRole(String deployRole) {
			this.deployRole = ((deployRole == null) || deployRole.isBlank()) ? null : deployRole;
			return this;
		}

		/**
		 * Gives the address the application is served at on AWS Emulator, as
		 * a stand in serves it once deployed there, since AWS Emulator has no
		 * hosting. The application is deployed for that address, and it is the
		 * application's address. Never used on AWS.
		 *
		 * @param emulatorAddress Address, such as
		 *                        <code>https://localhost:18443</code>, or
		 *                        <code>null</code> when not served.
		 * @return <code>this</code>.
		 */
		public Configuration emulatorAddress(String emulatorAddress) {
			this.emulatorAddress = ((emulatorAddress == null) || emulatorAddress.isBlank()) ? null
					: (emulatorAddress.endsWith("/") ? emulatorAddress.substring(0, emulatorAddress.length() - 1)
							: emulatorAddress);
			return this;
		}

		/**
		 * Gives the permissions boundary every role the application's stacks make
		 * carries, so a role can never do more than it allows, as the release
		 * pipeline's build does. No boundary when not given.
		 *
		 * @param permissionsBoundary ARN of the managed policy, or
		 *                            <code>null</code> for none.
		 * @return <code>this</code>.
		 */
		public Configuration permissionsBoundary(String permissionsBoundary) {
			this.permissionsBoundary = ((permissionsBoundary == null) || permissionsBoundary.isBlank()) ? null
					: permissionsBoundary;
			return this;
		}

		/**
		 * Gives the address of CodePipeline, for a stand in of the pipeline's run
		 * where AWS Emulator can not run it, as its CodeBuild runs no image.
		 *
		 * @param pipelineEndpoint Address, or <code>null</code> for AWS's.
		 * @return <code>this</code>.
		 */
		public Configuration pipelineEndpoint(URI pipelineEndpoint) {
			this.pipelineEndpoint = pipelineEndpoint;
			return this;
		}

		/**
		 * Specifies how often to check on CloudFormation, and how long a stack may
		 * take.
		 *
		 * @param pollInterval How often to check.
		 * @param stackTimeout Longest a stack may take, as CloudFront can take
		 *                     many minutes.
		 * @return <code>this</code>.
		 */
		public Configuration timing(Duration pollInterval, Duration stackTimeout) {
			this.pollInterval = pollInterval;
			this.stackTimeout = stackTimeout;
			return this;
		}

		Configuration edgeParts(EdgeParts edgeParts) {
			this.edgeParts = edgeParts;
			return this;
		}
	}

	/**
	 * What was deployed.
	 */
	public static class Result {

		private final String address;

		private final Map<String, String> stackNames;

		private final Map<String, Map<String, String>> outputs;

		private final List<String> unanswered;

		private Result(String address, Map<String, String> stackNames, Map<String, Map<String, String>> outputs,
				List<String> unanswered) {
			this.address = address;
			this.stackNames = Collections.unmodifiableMap(stackNames);
			this.outputs = Collections.unmodifiableMap(outputs);
			this.unanswered = List.copyOf(unanswered);
		}

		/**
		 * Obtains the names of what the work after deployment asked, but no answer
		 * was given, so it was not done. Such as
		 * <code>administrator.password</code>, when the application has sign in
		 * and no administrator, so one is to be added.
		 *
		 * @return Names of what was not answered.
		 */
		public List<String> getUnanswered() {
			return this.unanswered;
		}

		/**
		 * Obtains the application's address.
		 *
		 * @return Address, or empty if the application has no front door.
		 */
		public Optional<String> getAddress() {
			return Optional.ofNullable(this.address);
		}

		/**
		 * Obtains the names of the deployed stacks.
		 *
		 * @return Stack names by stack key.
		 */
		public Map<String, String> getStackNames() {
			return this.stackNames;
		}

		/**
		 * Obtains the outputs of the deployed stacks.
		 *
		 * @return Outputs by stack key.
		 */
		public Map<String, Map<String, String>> getOutputs() {
			return this.outputs;
		}
	}

	private final Configuration configuration;

	/**
	 * Names of what was asked, but not answered.
	 */
	private final List<String> unanswered = new ArrayList<>();

	/**
	 * Instantiate.
	 *
	 * @param configuration {@link Configuration}.
	 */
	public Deployer(Configuration configuration) {
		this.configuration = configuration;
	}

	/**
	 * Obtains the name of a stack.
	 *
	 * @param application Name of the application.
	 * @param stackKey    Key of the stack.
	 * @return Name of the stack.
	 */
	public static String stackName(String application, String stackKey) {
		return CloudFormationTemplate.MAIN_STACK.equals(stackKey) ? application
				: application + "-" + stackKey.toLowerCase(Locale.ROOT);
	}

	/**
	 * Obtains the name of the stack holding the uploaded code.
	 *
	 * @param application Name of the application.
	 * @return Name of the stack.
	 */
	public static String codeStackName(String application) {
		return application + "-code";
	}


	/*
	 * ============================ Repository ==============================
	 */

	/**
	 * Makes the application's CodeCommit repository, where its code is kept,
	 * when it is not in the account. No stack holds it, so removing or upgrading
	 * a stack never touches the code. It is made before the operations stack,
	 * whose pipeline runs from it. Needs the full rights of the person's sign
	 * in.
	 *
	 * @return <code>true</code> if made, <code>false</code> if already there.
	 */
	public boolean ensureRepository() {
		try (CodeCommitClient codeCommit = this.client(CodeCommitClient.builder(), this.configuration.region)) {
			try {
				codeCommit.getRepository((request) -> request.repositoryName(this.configuration.application));
				return false;
			} catch (software.amazon.awssdk.services.codecommit.model.RepositoryDoesNotExistException ex) {
				this.configuration.progress.accept("Creating the repository " + this.configuration.application);
				codeCommit.createRepository((request) -> request.repositoryName(this.configuration.application)
						.repositoryDescription("Code of " + this.configuration.application + ", kept by OfficeBuild"));
				return true;
			}
		}
	}

	/**
	 * Pushes a branch to the application's CodeCommit repository.
	 *
	 * @param folder Folder of the Git repository.
	 * @param branch Branch to push.
	 * @return {@link CodePush.Result}, {@link CodePush.Status#GONE} if there is
	 *         no repository.
	 * @throws Exception If fails to run Git.
	 */
	public CodePush.Result push(Path folder, String branch) throws Exception {
		return this.push(folder, branch, false);
	}

	/**
	 * Pushes a branch to the application's CodeCommit repository, replacing it
	 * there when forced.
	 *
	 * @param folder   Folder of the Git repository.
	 * @param branch   Branch to push.
	 * @param isForced Whether to replace the branch in the repository.
	 * @return {@link CodePush.Result}, {@link CodePush.Status#GONE} if there is
	 *         no repository.
	 * @throws Exception If fails to run Git.
	 */
	public CodePush.Result push(Path folder, String branch, boolean isForced) throws Exception {
		URI repository = this.repository();
		if (repository == null) {
			return new CodePush.Result(CodePush.Status.GONE, "");
		}
		this.configuration.progress.accept("Pushing " + branch + " of " + this.configuration.application);
		return CodePush.push(folder, branch, isForced, repository, this.configuration.region,
				this.configuration.access.getCredentials().resolveCredentials(),
				this.configuration.access.getCertificate().orElse(null));
	}

	/**
	 * Pushes a branch to the application's CodeCommit repository only if its
	 * branch there is still as last seen, as for the release branch, the lock.
	 *
	 * @param folder   Folder of the Git repository.
	 * @param branch   Branch to push.
	 * @param expected Commit the repository's branch must be at, or
	 *                 {@link CodePush#NOT_THERE}.
	 * @return {@link CodePush.Result}, {@link CodePush.Status#GONE} if there is
	 *         no repository.
	 * @throws Exception If fails to run Git.
	 */
	public CodePush.Result pushLeased(Path folder, String branch, String expected) throws Exception {
		URI repository = this.repository();
		if (repository == null) {
			return new CodePush.Result(CodePush.Status.GONE, "");
		}
		this.configuration.progress.accept("Pushing " + branch + " of " + this.configuration.application);
		return CodePush.pushLeased(folder, branch, expected, repository, this.configuration.region,
				this.configuration.access.getCredentials().resolveCredentials(),
				this.configuration.access.getCertificate().orElse(null));
	}

	/**
	 * Deletes a branch from the application's CodeCommit repository only if it
	 * is still as last seen, as for the release branch once released.
	 *
	 * @param folder   Folder of a Git repository, to run Git in.
	 * @param branch   Branch to delete.
	 * @param expected Commit the repository's branch must be at.
	 * @return {@link CodePush.Result}, {@link CodePush.Status#GONE} if there is
	 *         no repository.
	 * @throws Exception If fails to run Git.
	 */
	public CodePush.Result deleteBranchLeased(Path folder, String branch, String expected) throws Exception {
		URI repository = this.repository();
		if (repository == null) {
			return new CodePush.Result(CodePush.Status.GONE, "");
		}
		this.configuration.progress.accept("Deleting " + branch + " of " + this.configuration.application);
		return CodePush.deleteLeased(folder, branch, expected, repository, this.configuration.region,
				this.configuration.access.getCredentials().resolveCredentials(),
				this.configuration.access.getCertificate().orElse(null));
	}

	/**
	 * Deletes a branch from the application's CodeCommit repository, such as
	 * the release branch once released. One not there is deleted already.
	 *
	 * @param folder Folder of a Git repository, to run Git in.
	 * @param branch Branch to delete.
	 * @return {@link CodePush.Result}, {@link CodePush.Status#GONE} if there is
	 *         no repository.
	 * @throws Exception If fails to run Git.
	 */
	public CodePush.Result deleteBranch(Path folder, String branch) throws Exception {
		URI repository = this.repository();
		if (repository == null) {
			return new CodePush.Result(CodePush.Status.GONE, "");
		}
		this.configuration.progress.accept("Deleting " + branch + " of " + this.configuration.application);
		return CodePush.delete(folder, branch, repository, this.configuration.region,
				this.configuration.access.getCredentials().resolveCredentials(),
				this.configuration.access.getCertificate().orElse(null));
	}

	/**
	 * Fetches a branch from the application's CodeCommit repository, into
	 * {@link CodePush#FETCHED_PREFIX} and the branch's name, so whoever asked
	 * decides how to take it in.
	 *
	 * @param folder Folder of the Git repository.
	 * @param branch Branch to fetch.
	 * @return {@link CodePush.Result}, {@link CodePush.Status#GONE} if there is
	 *         no repository.
	 * @throws Exception If fails to run Git.
	 */
	public CodePush.Result fetch(Path folder, String branch) throws Exception {
		URI repository = this.repository();
		if (repository == null) {
			return new CodePush.Result(CodePush.Status.GONE, "");
		}
		this.configuration.progress.accept("Fetching " + branch + " of " + this.configuration.application);
		return CodePush.fetch(folder, branch, repository, this.configuration.region,
				this.configuration.access.getCredentials().resolveCredentials(),
				this.configuration.access.getCertificate().orElse(null));
	}

	/**
	 * Obtains the application's repository. Only CodeCommit's own answer that
	 * it does not exist is taken as none: being refused, or any other failure,
	 * is thrown, so a fault of access is never taken as the code being gone.
	 *
	 * @return Address to push to over HTTPS, or <code>null</code> if there is
	 *         no repository.
	 */
	private URI repository() {
		try (CodeCommitClient codeCommit = this.client(CodeCommitClient.builder(), this.configuration.region)) {
			URI announced = URI.create(codeCommit
					.getRepository((request) -> request.repositoryName(this.configuration.application))
					.repositoryMetadata().cloneUrlHttp());
			// AWS Emulator serves Git itself, at the same path, which it may announce on AWS's host
			return this.configuration.access.getEndpoint()
					.map((endpoint) -> endpoint.resolve("/v1/repos/" + this.configuration.application))
					.orElse(announced);
		} catch (software.amazon.awssdk.services.codecommit.model.RepositoryDoesNotExistException ex) {
			return null;
		}
	}

	/*
	 * ============================ Operations ==============================
	 */

	/**
	 * Obtains how the operations stack stands against this OfficeBuild.
	 *
	 * @return {@link Operations.Status}.
	 */
	public Operations.Status operationsStatus() {
		Map<String, String> outputs = this.operationsOutputs();
		return Operations.Status.of(outputs.isEmpty() ? null : outputs.get(Operations.VERSION_OUTPUT));
	}

	/**
	 * Obtains the outputs of the operations stack, such as the deploy role and
	 * the boundary.
	 *
	 * @return Outputs, empty if there is no operations stack.
	 */
	public Map<String, String> operationsOutputs() {
		return this.existingOutputs(this.configuration.region, Operations.stackName(this.configuration.application));
	}

	/**
	 * Makes the operations stack, or upgrades an older one, first making the
	 * code's repository it runs from if it is not there. Needs the full rights
	 * of the person's sign in. One made by a newer OfficeBuild is never
	 * changed.
	 *
	 * @param officebuildVersion Version of OfficeBuild the application names, so
	 *                           the deploy project starts on its image.
	 * @param imageRepository    Repository of the build images, or
	 *                           <code>null</code> as
	 *                           {@link Operations#imageRepository(String, String, java.util.function.Supplier, String)}.
	 * @return Outputs of the operations stack.
	 * @throws Exception If fails to make or upgrade it.
	 */
	public Map<String, String> ensureOperations(String officebuildVersion, String imageRepository)
			throws Exception {
		String name = Operations.stackName(this.configuration.application);
		Operations.Status status = this.operationsStatus();
		if (status != Operations.Status.newer) {
			this.ensureRepository();
		}
		if (status == Operations.Status.current) {
			this.configuration.progress.accept(name + " is current");
			return this.operationsOutputs();
		} else if (status == Operations.Status.newer) {
			throw new IllegalStateException(name + " was made by a newer OfficeBuild, so is left as it is");
		}
		String images = Operations.imageRepository(imageRepository, officebuildVersion, () -> {
			try (StsClient sts = this.client(StsClient.builder(), this.configuration.region)) {
				return sts.getCallerIdentity().account();
			}
		}, this.configuration.region.id());

		// An upgrade keeps the image Check version last set
		String deployImage = images + ":" + officebuildVersion;
		if (status == Operations.Status.older) {
			try (CodeBuildClient codeBuild = this.client(CodeBuildClient.builder(), this.configuration.region)) {
				List<software.amazon.awssdk.services.codebuild.model.Project> projects = codeBuild
						.batchGetProjects((request) -> request.names(this.configuration.application + "-deploy"))
						.projects();
				if (!projects.isEmpty()) {
					deployImage = projects.get(0).environment().image();
				}
			}
		}

		// Made with the person's own rights, never the deploy role
		return this.deployStack(this.configuration.region, name, Operations.template(),
				Map.of("Application", this.configuration.application, "ImageRepository", images, "DeployImage",
						deployImage),
				null, null);
	}

	/**
	 * Makes the read only role, {@link Operations#INVESTIGATE_ROLE}, or brings
	 * it up to date. It is one in each account, for every application, taken
	 * from the person's sign in for an hour at most. Needs the full rights of the
	 * person's sign in.
	 *
	 * @return ARN of the role.
	 * @throws Exception If fails to make it.
	 */
	public String ensureInvestigateRole() throws Exception {
		String account;
		try (StsClient sts = this.client(StsClient.builder(), this.configuration.region)) {
			account = sts.getCallerIdentity().account();
		}
		ObjectMapper mapper = new ObjectMapper();
		String trust = mapper.writeValueAsString(Map.of("Version", "2012-10-17", "Statement",
				List.of(Map.of("Effect", "Allow", "Principal", Map.of("AWS", "arn:aws:iam::" + account + ":root"),
						"Action", "sts:AssumeRole"))));
		String denied = mapper.writeValueAsString(Map.of("Version", "2012-10-17", "Statement",
				List.of(Map.of("Effect", "Deny", "Action", Operations.INVESTIGATE_DENIED, "Resource", "*"))));
		String name = Operations.INVESTIGATE_ROLE;
		try (IamClient iam = this.client(IamClient.builder(), this.configuration.region)) {
			String arn;
			try {
				arn = iam.getRole((request) -> request.roleName(name)).role().arn();
				iam.updateAssumeRolePolicy((request) -> request.roleName(name).policyDocument(trust));
				this.configuration.progress.accept("Updating " + name);
			} catch (NoSuchEntityException ex) {
				this.configuration.progress.accept("Creating " + name);
				arn = iam.createRole((request) -> request.roleName(name).assumeRolePolicyDocument(trust)
						.maxSessionDuration(3600)
						.description("Reads the account, never its data or secrets, for the AI looking into a problem "
								+ "with the person. Kept by OfficeBuild"))
						.role().arn();
			}
			iam.putRolePolicy((request) -> request.roleName(name).policyName("no-data").policyDocument(denied));
			iam.attachRolePolicy((request) -> request.roleName(name).policyArn(Operations.READ_ONLY_POLICY));
			return arn;
		}
	}

	/**
	 * Statuses of a stack that failed to be created, so cannot be updated and is
	 * removed before it is made again.
	 */
	private static final List<String> FAILED_TO_CREATE = List.of("ROLLBACK_COMPLETE", "ROLLBACK_FAILED",
			"DELETE_FAILED", "REVIEW_IN_PROGRESS");

	/**
	 * Whether a stack is changing, so is waited for before it is changed again.
	 * A stack in review is not: its change set was made but never run, such as
	 * when a run was stopped part way, so it holds nothing and never changes by
	 * itself.
	 */
	private static boolean isChanging(String status) {
		return status.endsWith("_IN_PROGRESS") && !"REVIEW_IN_PROGRESS".equals(status);
	}

	/**
	 * Obtains how the pipeline's latest run went.
	 *
	 * @return {@link Operations.Run}.
	 */
	public Operations.Run latestRun() {
		return this.run(null).run();
	}

	/**
	 * Obtains how the pipeline's latest run of a commit is going. A run started
	 * again for the same commit is the latest.
	 *
	 * @param commit Commit, or <code>null</code> for the latest run of any.
	 * @return {@link Operations.Progress}.
	 */
	public Operations.Progress run(String commit) {
		String pipeline = this.operationsOutputs().get(Operations.PIPELINE_OUTPUT);
		if (pipeline == null) {
			return new Operations.Progress(Operations.Run.none, null, null);
		}
		try (CodePipelineClient codePipeline = this.pipelineClient()) {
			PipelineExecutionSummary run = null;
			for (PipelineExecutionSummary candidate : codePipeline
					.listPipelineExecutionsPaginator((request) -> request.pipelineName(pipeline).maxResults(20))
					.pipelineExecutionSummaries()) {
				if ((commit == null) || candidate.sourceRevisions().stream()
						.anyMatch((revision) -> commit.equals(revision.revisionId()))) {
					run = candidate; // newest first
					break;
				}
			}
			if (run == null) {
				return new Operations.Progress(Operations.Run.none, null, null);
			}
			String id = run.pipelineExecutionId();
			switch (run.status()) {
			case IN_PROGRESS:
			case STOPPING:
				return this.running(codePipeline, pipeline, id);
			case SUCCEEDED:
				return new Operations.Progress(Operations.Run.succeeded, null, null);
			case FAILED:
				break;
			default:
				return new Operations.Progress(Operations.Run.failed, null, null);
			}

			// Which action failed, and for Check version, why
			for (ActionExecutionDetail action : codePipeline
					.listActionExecutions((request) -> request.pipelineName(pipeline)
							.filter((filter) -> filter.pipelineExecutionId(id)))
					.actionExecutionDetails()) {
				if (action.status() != ActionExecutionStatus.FAILED) {
					continue;
				}
				if (Operations.DEPLOY_ACTION.equals(action.actionName())) {
					return new Operations.Progress(Operations.Run.deploy_failed, null, null);
				}
				if (Operations.CHECK_VERSION_ACTION.equals(action.actionName())) {
					String build = buildId(action);
					return new Operations.Progress("image_not_found".equals(this.checkVersionStatus(build))
							? Operations.Run.image_not_found
							: Operations.Run.failed, null, null);
				}
			}
			return new Operations.Progress(Operations.Run.failed, null, null);
		}
	}

	/**
	 * Obtains how a run under way is going: the action running, and while it
	 * deploys, how many of the application's parts are made.
	 */
	private Operations.Progress running(CodePipelineClient codePipeline, String pipeline, String id) {
		for (ActionExecutionDetail action : codePipeline.listActionExecutions(
				(request) -> request.pipelineName(pipeline).filter((filter) -> filter.pipelineExecutionId(id)))
				.actionExecutionDetails()) {
			if (action.status() == ActionExecutionStatus.IN_PROGRESS) {
				Operations.Parts parts = null;
				if (Operations.DEPLOY_ACTION.equals(action.actionName())) {
					try {
						parts = Operations.partsMade(this.buildLog(buildId(action)));
					} catch (software.amazon.awssdk.core.exception.SdkException ex) {
						// Read only to tell, so never stops the run being followed
					}
				}
				return new Operations.Progress(Operations.Run.running, action.actionName(), parts);
			}
		}
		return new Operations.Progress(Operations.Run.running, null, null);
	}

	/**
	 * Obtains the id of an action's build, or <code>null</code> if none yet.
	 */
	private static String buildId(ActionExecutionDetail action) {
		return (action.output() == null) || (action.output().executionResult() == null) ? null
				: action.output().executionResult().externalExecutionId();
	}

	/**
	 * Starts a run of the pipeline, deploying a commit of the release branch,
	 * as a push to it starts nothing.
	 *
	 * @param commit Commit to deploy, or <code>null</code> for the release
	 *               branch as it now is.
	 * @return Id of the run, or <code>null</code> if no operations stack.
	 */
	public String startRun(String commit) {
		String pipeline = this.operationsOutputs().get(Operations.PIPELINE_OUTPUT);
		if (pipeline == null) {
			return null;
		}
		try (CodePipelineClient codePipeline = this.pipelineClient()) {
			this.configuration.progress.accept("Starting " + pipeline);
			return codePipeline.startPipelineExecution((request) -> {
				request.name(pipeline);
				if (commit != null) {
					request.sourceRevisions((revision) -> revision.actionName(Operations.SOURCE_ACTION)
							.revisionType(SourceRevisionType.COMMIT_ID).revisionValue(commit));
				}
			}).pipelineExecutionId();
		}
	}

	/**
	 * Obtains the client of CodePipeline, at its stand in if given.
	 */
	private CodePipelineClient pipelineClient() {
		CodePipelineClientBuilder builder = this.configuration.access.configure(CodePipelineClient.builder(),
				this.configuration.region);
		if (this.configuration.pipelineEndpoint != null) {
			builder.endpointOverride(this.configuration.pipelineEndpoint);
		}
		return builder.build();
	}

	/**
	 * Reads the status Check version wrote in its build's log.
	 *
	 * @param buildId Id of Check version's build.
	 * @return Status, or <code>null</code> if not found.
	 */
	private String checkVersionStatus(String buildId) {
		String status = null;
		for (String line : this.buildLog(buildId)) {
			String found = Operations.checkVersionStatus(line);
			if (found != null) {
				status = found;
			}
		}
		return status;
	}

	/**
	 * Most pages read of a build's log, each up to 10,000 lines.
	 */
	private static final int MAX_LOG_PAGES = 10;

	/**
	 * Reads the log of a build, so far.
	 *
	 * @param buildId Id of the build, or <code>null</code> if none.
	 * @return Lines, empty if there is no log yet.
	 */
	private List<String> buildLog(String buildId) {
		List<String> lines = new ArrayList<>();
		if (buildId == null) {
			return lines;
		}
		try (CodeBuildClient codeBuild = this.client(CodeBuildClient.builder(), this.configuration.region);
				CloudWatchLogsClient logs = this.client(CloudWatchLogsClient.builder(), this.configuration.region)) {
			List<Build> builds = codeBuild.batchGetBuilds((request) -> request.ids(buildId)).builds();
			if (builds.isEmpty() || (builds.get(0).logs() == null) || (builds.get(0).logs().streamName() == null)) {
				return lines;
			}
			LogsLocation location = builds.get(0).logs();
			String next = null;
			for (int i = 0; i < MAX_LOG_PAGES; i++) {
				String token = next;
				var page = logs.getLogEvents((request) -> request.logGroupName(location.groupName())
						.logStreamName(location.streamName()).startFromHead(true).nextToken(token));
				for (OutputLogEvent event : page.events()) {
					lines.add(String.valueOf(event.message()));
				}
				next = page.nextForwardToken();
				if ((next == null) || next.equals(token)) {
					break; // the same again is the end
				}
			}
			return lines;
		}
	}

	/*
	 * ============================ Deploy ==================================
	 */

	/**
	 * Indicates whether a deployment's stacks make a type of resource, such as a
	 * DSQL cluster, so running locally can start what stands in for it.
	 *
	 * @param deployment   Deployment the key command wrote.
	 * @param resourceType Resource type, such as <code>AWS::DSQL::Cluster</code>.
	 * @return <code>true</code> if a stack makes one.
	 * @throws IOException If fails to read the deployment.
	 */
	public static boolean isUsing(Path deployment, String resourceType) throws IOException {
		java.util.regex.Pattern type = java.util.regex.Pattern
				.compile("\"Type\"\\s*:\\s*\"" + java.util.regex.Pattern.quote(resourceType) + "\"");
		for (Manifest.Stack stack : Manifest.read(deployment).stacks) {
			if (type.matcher(stack.templateBody).find()) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Address given the application on AWS Emulator, which has no hosting to
	 * give it one. Under <code>.invalid</code>, so it is never reached.
	 */
	static final String EMULATOR_ORIGIN = "https://application.emulator.invalid";

	/**
	 * Deploys the application.
	 *
	 * @return {@link Result}.
	 * @throws Exception If fails to deploy.
	 */
	public Result deploy() throws Exception {
		if (this.isEmulator()) {
			this.configuration.progress.accept("Deploying to AWS Emulator, without the hosting it does not have");
		}
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		this.checkArtifacts(manifest);
		this.checkProvidedSecrets(manifest);
		AfterDeploymentContext deployed = this.deployedContext(manifest);
		Map<String, String> answers = this.ask(manifest.afterDeployments, deployed);

		// Work before the stacks, such as migrating the database, so a stack that
		// fails leaves the live code running. On the first deploy, all is after
		List<AfterDeploymentWork> beforeStacks = new ArrayList<>();
		for (AfterDeploymentWork work : manifest.afterDeployments) {
			if (Boolean.TRUE.equals(ofDeployed(deployed, work::isBeforeStacks, () -> false))) {
				beforeStacks.add(work);
			}
		}
		if (!beforeStacks.isEmpty()) {
			AfterDeploymentContext before = this.context(manifest, this.mainOutputs(manifest), this.address(manifest),
					answers);
			for (AfterDeploymentWork work : beforeStacks) {
				this.configuration.progress.accept("Running " + work.getId() + " before the stacks");
				work.run(before);
			}
		}

		// Code first, as the stacks are given where it is
		Map<String, String> parameters = new HashMap<>();
		boolean isCode = manifest.uploads.stream().anyMatch((upload) -> Upload.LAMBDA_CODE.equals(upload.getType()));
		boolean isCodeParameter = manifest.stacks.stream()
				.anyMatch((stack) -> stack.parameters.contains("CodeBucket"));
		String codeBucket = null;
		if (isCode || isCodeParameter) {
			codeBucket = this.ensureCodeBucket();
			parameters.put("CodeBucket", codeBucket);
			for (Upload upload : manifest.uploads) {
				if (Upload.LAMBDA_CODE.equals(upload.getType())) {
					parameters.put((String) upload.getSettings().get(Upload.PARAMETER),
							this.uploadCode(codeBucket, upload.getComponent()));
				}
			}
		}

		// Where the secrets were last kept, as once no component uses secrets the
		// manifest no longer says, though those left there are to be removed
		String keptSecretsPath = this.keptSecretsPath();

		// Stacks, in order, each given the outputs of those before
		Map<String, String> stackNames = new LinkedHashMap<>();
		Map<String, Map<String, String>> outputs = new LinkedHashMap<>();
		String address = null;
		boolean isEmulator = this.isEmulator();
		EdgeParts edgeParts = this.edgeParts(manifest).orElse(null);
		for (Manifest.Stack stack : manifest.stacks) {
			String name = stackName(this.configuration.application, stack.key);
			Region region = this.region(stack);

			// Made without a stack, each given the outputs of those before
			if ((edgeParts != null) && EdgeParts.isEdge(stack.key)) {
				outputs.put(stack.key, edgeParts.deploy(this.configuration.application, stack.key, stack.templateBody,
						inputs(stack, outputs, null)));
				if (FrontDoor.EDGE_LAST_STACK.equals(stack.key)) {
					edgeParts.removeUnusedCertificates(this.configuration.application,
							outputs.getOrDefault(FrontDoor.EDGE_FIRST_STACK, Map.of())
									.get(FrontDoor.CERTIFICATE_ARN_OUTPUT));
				}
				continue;
			}

			// AWS Emulator has no hosting, such as CloudFront, so it is left out, as
			// when run locally, and the application has no address
			String templateBody = stack.templateBody;
			Set<String> stackParameters = new LinkedHashSet<>(stack.parameters);
			Set<String> used = null;
			if (isEmulator) {
				LocalStack local = new LocalStack(stack.key, stack.templateBody, stack.notRunLocally);
				if (local.templateBody == null) {
					this.configuration.progress.accept("Leaving out " + stack.key + ", as AWS Emulator has no hosting");
					continue;
				}
				templateBody = local.templateBody;
				stackParameters.retainAll(local.parameters);
				used = local.parameters;
			}
			if (this.configuration.permissionsBoundary != null) {
				templateBody = withBoundary(templateBody, this.configuration.permissionsBoundary);
			}
			stackNames.put(stack.key, name);
			Map<String, String> given = inputs(stack, outputs, used);
			Map<String, String> existingOutputs = this.existingOutputs(region, name);
			for (String parameter : stackParameters) {
				if (given.containsKey(parameter)) {
					continue;
				} else if (stack.generatedParameters.contains(parameter)) {
					given.put(parameter, GENERATED);
				} else if (parameters.containsKey(parameter)) {
					given.put(parameter, parameters.get(parameter));
				} else if (FrontDoor.ORIGIN_PARAMETER.equals(parameter)
						&& existingOutputs.containsKey(FrontDoor.ADDRESS_OUTPUT)) {
					given.put(parameter, existingOutputs.get(FrontDoor.ADDRESS_OUTPUT));
				} else if (isEmulator && FrontDoor.ORIGIN_PARAMETER.equals(parameter)
						&& (this.configuration.emulatorAddress != null)) {
					given.put(parameter, this.configuration.emulatorAddress); // as the stand in serves it
				} else if (isEmulator && FrontDoor.ORIGIN_PARAMETER.equals(parameter)
						&& !stack.parameterDefaults.containsKey(parameter)) {
					given.put(parameter, EMULATOR_ORIGIN);
				} else if (!stack.parameterDefaults.containsKey(parameter)) {
					throw new IllegalStateException(
							"Nothing gives parameter " + parameter + " of stack " + stack.key);
				}
			}
			Map<String, String> stackOutputs = this.deployStack(region, name, templateBody, given, codeBucket);

			// The application's address, given back once CloudFront gives it
			if (stackParameters.contains(FrontDoor.ORIGIN_PARAMETER)
					&& stackOutputs.containsKey(FrontDoor.ADDRESS_OUTPUT)) {
				address = stackOutputs.get(FrontDoor.ADDRESS_OUTPUT);
				if (!address.equals(given.get(FrontDoor.ORIGIN_PARAMETER))) {
					this.configuration.progress.accept("Giving the application its address " + address);
					given.put(FrontDoor.ORIGIN_PARAMETER, address);
					stackOutputs = this.deployStack(region, name, templateBody, given, codeBucket);
				}
			}
			outputs.put(stack.key, stackOutputs);
		}

		// Served by a stand in on AWS Emulator, which has no hosting
		if ((address == null) && isEmulator && (this.configuration.emulatorAddress != null)) {
			address = this.configuration.emulatorAddress;
		}

		// Secrets, then the work CloudFormation cannot do
		this.writeSecrets(manifest);
		AfterDeploymentContext context = this.context(manifest, outputs.getOrDefault(CloudFormationTemplate.MAIN_STACK,
				Map.of()), address, answers);
		for (AfterDeploymentWork work : manifest.afterDeployments) {
			if (beforeStacks.contains(work)) {
				continue; // already run
			}
			this.configuration.progress.accept("Running " + work.getId());
			work.run(context);
		}

		// Only the secrets the application still declares, as each component removed takes its own
		this.removeUnusedSecrets(manifest, keptSecretsPath);

		// Files, once their buckets exist
		for (Upload upload : manifest.uploads) {
			if (Upload.FILES.equals(upload.getType())) {
				String output = (String) upload.getSettings().get(Upload.OUTPUT);
				String bucket = outputs.values().stream().map((stackOutputs) -> stackOutputs.get(output))
						.filter((value) -> value != null).findFirst().orElse(null);
				if ((bucket == null) && isEmulator) {
					// Its bucket is hosting, left out on AWS Emulator
					continue;
				} else if (bucket == null) {
					throw new IllegalStateException(
							"No stack gave output " + output + " for the files of " + upload.getComponent());
				}
				@SuppressWarnings("unchecked")
				List<String> exclude = (List<String>) upload.getSettings().getOrDefault(Upload.EXCLUDE, List.of());
				this.uploadFiles(bucket, upload.getComponent(), exclude);
			}
		}

		this.configuration.progress.accept(
				(address != null) ? "Deployed " + this.configuration.application + " at " + address
						: "Deployed " + this.configuration.application);
		return new Result(address, stackNames, outputs, this.unanswered);
	}

	/**
	 * Seed data failed to load, such as not being in its format. The message
	 * says what is wrong, so whoever wrote the seed data can correct it.
	 */
	public static class SeedNotLoadedException extends Exception {

		private static final long serialVersionUID = 1L;

		private SeedNotLoadedException(String id, Exception cause) {
			super("Seed data " + id + " not loaded: " + cause.getMessage(), cause);
		}
	}

	/**
	 * What runs locally, once deployed to AWS Emulator.
	 */
	public static class LocalResult {

		/**
		 * A function to run in a JVM of its own.
		 */
		public static class Function {

			private final String handler;

			private final Map<String, String> environment;

			private final String logGroup;

			private Function(String handler, Map<String, String> environment, String logGroup) {
				this.handler = handler;
				this.environment = environment;
				this.logGroup = logGroup;
			}

			/**
			 * Obtains the handler.
			 *
			 * @return Handler, such as <code>package.Class::handleRequest</code>.
			 */
			public String getHandler() {
				return this.handler;
			}

			/**
			 * Obtains the environment the function is given, as on Lambda.
			 *
			 * @return Environment variables.
			 */
			public Map<String, String> getEnvironment() {
				return this.environment;
			}

			/**
			 * Obtains the function's log group, in the emulator.
			 *
			 * @return Name of the log group, or <code>null</code> if none.
			 */
			public String getLogGroup() {
				return this.logGroup;
			}
		}

		private final Function function;

		private final boolean isFrontEnd;

		private final List<String> functionPaths;

		private final List<SessionLookup> sessionLookups;

		private final List<String> signIns;

		private final Map<String, Duration> schedules;

		private final AfterDeploymentContext context;

		private final List<net.officefloor.cloud.cloudformation.LocalStandIn> standIns;

		private final Path seed;

		private LocalResult(Function function, boolean isFrontEnd, List<String> functionPaths,
				List<SessionLookup> sessionLookups, List<String> signIns, Map<String, Duration> schedules,
				AfterDeploymentContext context,
				List<net.officefloor.cloud.cloudformation.LocalStandIn> standIns, Path seed) {
			this.function = function;
			this.isFrontEnd = isFrontEnd;
			this.functionPaths = functionPaths;
			this.sessionLookups = sessionLookups;
			this.signIns = signIns;
			this.schedules = schedules;
			this.context = context;
			this.standIns = standIns;
			this.seed = seed;
		}

		/**
		 * Starts the stand ins the application's parts need locally, for services
		 * AWS Emulator does not serve, such as Cognito's sign in page.
		 *
		 * @return {@link net.officefloor.cloud.cloudformation.LocalStandInType.Started}
		 *         instances, to close once the application stops.
		 * @throws Exception If one fails to start, with those started closed.
		 */
		public List<net.officefloor.cloud.cloudformation.LocalStandInType.Started> startStandIns() throws Exception {
			List<net.officefloor.cloud.cloudformation.LocalStandInType.Started> started = new ArrayList<>();
			try {
				for (net.officefloor.cloud.cloudformation.LocalStandIn standIn : this.standIns) {
					started.add(standIn.start(this.seed, this.context));
				}
			} catch (Exception ex) {
				for (net.officefloor.cloud.cloudformation.LocalStandInType.Started closing : started) {
					closing.close();
				}
				throw ex;
			}
			return started;
		}

		/**
		 * Obtains the paths of the endpoints signing a person in with a user name
		 * and password, as the application's parts describe them.
		 *
		 * @return Paths, such as <code>/api/auth/login</code>.
		 */
		public List<String> getSignIns() {
			return this.signIns;
		}

		/**
		 * Obtains the work the application does on a schedule, which AWS calls by a
		 * rule.
		 *
		 * @return How often, by path, such as
		 *         <code>/api/schedule/payments/check</code>.
		 */
		public Map<String, Duration> getSchedules() {
			return this.schedules;
		}

		/**
		 * <p>
		 * Opens the sessions of the application, to look up who a request is
		 * signed in as, through each {@link SessionLookup} it describes. The first
		 * to find the request signed in answers.
		 * <p>
		 * Opened with the {@link SessionLookupType} of the modules of the thread's
		 * context class loader, as the seed data is loaded.
		 *
		 * @return {@link SessionLookupType.Sessions}, finding none signed in when
		 *         the application keeps no sessions. Close it once done.
		 * @throws Exception If fails to open them.
		 */
		public SessionLookupType.Sessions openSessions() throws Exception {
			List<SessionLookupType.Sessions> opened = new ArrayList<>();
			try {
				for (SessionLookup lookup : this.sessionLookups) {
					opened.add(lookup.open(this.context));
				}
			} catch (Exception ex) {
				for (SessionLookupType.Sessions closing : opened) {
					closing.close();
				}
				throw ex;
			}
			return new SessionLookupType.Sessions() {

				@Override
				public java.util.Optional<SessionLookupType.SignedIn> signedIn(Map<String, String> cookies)
						throws Exception {
					for (SessionLookupType.Sessions sessions : opened) {
						java.util.Optional<SessionLookupType.SignedIn> signedIn = sessions.signedIn(cookies);
						if (signedIn.isPresent()) {
							return signedIn;
						}
					}
					return java.util.Optional.empty();
				}

				@Override
				public void close() throws Exception {
					for (SessionLookupType.Sessions closing : opened) {
						closing.close();
					}
				}
			};
		}

		/**
		 * Obtains the function.
		 *
		 * @return {@link Function}, or <code>null</code> if the application has
		 *         none.
		 */
		public Function getFunction() {
			return this.function;
		}

		/**
		 * Indicates whether a front end's files are served, with only
		 * {@link #getFunctionPaths()} sent to the function.
		 *
		 * @return <code>true</code> if a front end is served.
		 */
		public boolean isFrontEnd() {
			return this.isFrontEnd;
		}

		/**
		 * Obtains the paths sent to the function when a front end is served.
		 *
		 * @return Path prefixes, such as <code>/api/</code>.
		 */
		public List<String> getFunctionPaths() {
			return this.functionPaths;
		}
	}

	/**
	 * <p>
	 * Deploys the application to AWS Emulator, to run it locally, then loads its
	 * seed data.
	 * <p>
	 * Only what the function uses is deployed. The hosting each part marks as
	 * left out locally runs by other means: the function in a JVM of its own,
	 * behind a local function URL serving the front end's files. So no code or
	 * files are uploaded. The work after deployment runs as on AWS, with no
	 * answers, as there is no person to ask.
	 *
	 * @param origin Address the application runs at locally, such as
	 *               <code>https://localhost:8443</code>.
	 * @param seed   The application's seed folder.
	 * @return {@link LocalResult}.
	 * @throws SeedNotLoadedException If seed data fails to load.
	 * @throws Exception              If fails to deploy.
	 */
	public LocalResult deployLocally(String origin, Path seed) throws Exception {
		if (!this.isEmulator()) {
			throw new IllegalStateException("Running locally deploys only to AWS Emulator");
		}
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		this.writeLocalSecrets(manifest);
		this.checkProvidedSecrets(manifest);

		// Stacks, in order, without their hosting
		Map<String, Map<String, String>> outputs = new LinkedHashMap<>();
		List<LocalStack.Function> functions = new ArrayList<>();
		Map<LocalStack.Function, String> functionStacks = new LinkedHashMap<>();
		boolean isFrontEnd = false;
		List<String> functionPaths = new ArrayList<>();
		for (Manifest.Stack stack : manifest.stacks) {
			LocalStack local = new LocalStack(stack.key, stack.templateBody, stack.notRunLocally);
			for (LocalStack.Function function : local.functions) {
				functions.add(function);
				functionStacks.put(function, stack.key);
			}
			isFrontEnd |= local.isFrontEnd;
			functionPaths.addAll(local.functionPaths);
			if (local.templateBody == null) {
				this.configuration.progress.accept("Leaving out " + stack.key + ", as it is all hosting");
				continue;
			}
			Map<String, String> given = new LinkedHashMap<>();
			for (Map<String, String> input : stack.inputs) {
				if (local.parameters.contains(input.get("Parameter"))) {
					String value = outputs.getOrDefault(input.get("Stack"), Map.of()).get(input.get("Output"));
					if (value == null) {
						throw new IllegalStateException("Stack " + input.get("Stack") + " gave no output "
								+ input.get("Output") + " for " + stack.key + " when run locally");
					}
					given.put(input.get("Parameter"), value);
				}
			}
			for (String parameter : local.parameters) {
				if (given.containsKey(parameter)) {
					continue;
				} else if (stack.generatedParameters.contains(parameter)) {
					given.put(parameter, GENERATED);
				} else if (FrontDoor.ORIGIN_PARAMETER.equals(parameter)) {
					given.put(parameter, origin);
				} else if (!stack.parameterDefaults.containsKey(parameter)) {
					throw new IllegalStateException(
							"Nothing gives parameter " + parameter + " of stack " + stack.key + " when run locally");
				}
			}
			outputs.put(stack.key, this.deployStack(this.region(stack),
					stackName(this.configuration.application, stack.key), local.templateBody, given, null));
		}
		if (functions.size() > 1) {
			throw new IllegalStateException("Only one function runs locally, but the application has "
					+ functions.size());
		}

		// Secrets, then the work CloudFormation cannot do, then the seed data
		this.writeSecrets(manifest);
		AfterDeploymentContext context = this.context(manifest,
				outputs.getOrDefault(CloudFormationTemplate.MAIN_STACK, Map.of()), origin, Map.of());
		for (AfterDeploymentWork work : manifest.afterDeployments) {
			this.configuration.progress.accept("Running " + work.getId());
			work.run(context);
		}
		for (Seed loading : manifest.seeds) {
			this.configuration.progress.accept("Loading seed data " + loading.getId());
			try {
				loading.load(seed, context);
			} catch (Exception ex) {
				throw new SeedNotLoadedException(loading.getId(), ex);
			}
		}

		// The function, with the environment the stack gives it
		LocalResult.Function function = localFunction(functions, functionStacks, outputs);
		this.configuration.progress.accept("Deployed " + this.configuration.application + " to run locally");
		return new LocalResult(function, isFrontEnd, List.copyOf(functionPaths), manifest.sessionLookups,
				manifest.signIns.stream().map(net.officefloor.cloud.cloudformation.SignIn::getPath).toList(),
				manifest.schedules, context, manifest.localStandIns, seed);
	}

	/**
	 * The function run locally, given what its stacks gave.
	 */
	private static LocalResult.Function localFunction(List<LocalStack.Function> functions,
			Map<LocalStack.Function, String> functionStacks, Map<String, Map<String, String>> outputs) {
		if (functions.isEmpty()) {
			return null;
		}
		LocalStack.Function found = functions.get(0);
		Map<String, String> stackOutputs = outputs.getOrDefault(functionStacks.get(found), Map.of());
		Map<String, String> environment = new LinkedHashMap<>(found.environment);
		for (Map.Entry<String, String> output : found.environmentOutputs.entrySet()) {
			String value = stackOutputs.get(output.getKey());
			if (value == null) {
				throw new IllegalStateException("No value for " + output.getValue() + " of the function");
			}
			environment.put(output.getValue(), value);
		}
		String logGroup = (found.logGroupOutput == null) ? null : stackOutputs.get(found.logGroupOutput);
		return new LocalResult.Function(found.handler, Map.copyOf(environment), logGroup);
	}

	/**
	 * <p>
	 * Serves the application as already deployed to AWS Emulator, without
	 * deploying it, as its hosting would on AWS. AWS Emulator has no hosting, so
	 * a stand in serves it, at the address it was deployed for, given by
	 * {@link Configuration#emulatorAddress(String)}.
	 * <p>
	 * Nothing deployed is changed: no secret is written, no work after
	 * deployment is run, and no seed data is loaded, as on AWS.
	 *
	 * @param seed The application's seed folder, for the stand ins.
	 * @return {@link LocalResult}.
	 * @throws Exception If fails, or the application is not deployed.
	 */
	public LocalResult serveDeployed(Path seed) throws Exception {
		if (!this.isEmulator()) {
			throw new IllegalStateException("Only an application deployed to AWS Emulator is served locally");
		}
		if (this.configuration.emulatorAddress == null) {
			throw new IllegalStateException("No address to serve " + this.configuration.application + " at");
		}
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		Map<String, Map<String, String>> outputs = new LinkedHashMap<>();
		List<LocalStack.Function> functions = new ArrayList<>();
		Map<LocalStack.Function, String> functionStacks = new LinkedHashMap<>();
		boolean isFrontEnd = false;
		List<String> functionPaths = new ArrayList<>();
		for (Manifest.Stack stack : manifest.stacks) {
			LocalStack local = new LocalStack(stack.key, stack.templateBody, stack.notRunLocally);
			for (LocalStack.Function function : local.functions) {
				functions.add(function);
				functionStacks.put(function, stack.key);
			}
			isFrontEnd |= local.isFrontEnd;
			functionPaths.addAll(local.functionPaths);
			if (local.templateBody == null) {
				continue; // all hosting, so never deployed to AWS Emulator
			}
			Map<String, String> existing = this.existingOutputs(this.region(stack),
					stackName(this.configuration.application, stack.key));
			if (existing.isEmpty() && CloudFormationTemplate.MAIN_STACK.equals(stack.key)) {
				throw new IllegalStateException(this.configuration.application + " is not deployed. Deploy it first");
			}
			outputs.put(stack.key, existing);
		}
		if (functions.size() > 1) {
			throw new IllegalStateException("Only one function is served locally, but the application has "
					+ functions.size());
		}
		AfterDeploymentContext context = this.context(manifest,
				outputs.getOrDefault(CloudFormationTemplate.MAIN_STACK, Map.of()), this.configuration.emulatorAddress,
				Map.of());
		this.configuration.progress
				.accept("Serving " + this.configuration.application + " as deployed, at " + this.configuration.emulatorAddress);
		return new LocalResult(localFunction(functions, functionStacks, outputs), isFrontEnd, List.copyOf(functionPaths),
				manifest.sessionLookups,
				manifest.signIns.stream().map(net.officefloor.cloud.cloudformation.SignIn::getPath).toList(),
				manifest.schedules, context, manifest.localStandIns, seed);
	}

	/**
	 * Runs one type of work after deployment again on the deployed application,
	 * with further settings, asking what it needs. Such as adding a user.
	 *
	 * @param type    Type of the work, such as <code>cognito-users</code>.
	 * @param further Further settings for the work, such as what to do.
	 * @throws Exception If fails, or the application is not deployed or has no
	 *                   such work.
	 */
	public void run(String type, Map<String, Object> further) throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		AfterDeploymentWork work = manifest.afterDeployments.stream().filter((candidate) -> type.equals(candidate.getType()))
				.findFirst().orElseThrow(() -> new IllegalStateException(
						this.configuration.application + " has no work of type " + type));
		AfterDeploymentContext deployed = this.deployedContext(manifest);
		if (deployed == null) {
			throw new IllegalStateException(this.configuration.application + " is not deployed. Deploy it first");
		}
		AfterDeploymentWork again = work.with(further);
		Map<String, String> answers = this.ask(List.of(again), deployed);
		this.configuration.progress.accept("Running " + work.getId());
		again.run(this.context(manifest, this.mainOutputs(manifest), this.address(manifest), answers));
	}

	/**
	 * A field of a way an administrator is made, typed on OfficeAssistant's
	 * page.
	 *
	 * @param name     Name the answer is given by.
	 * @param label    What the person reads.
	 * @param isSecret Whether it is never shown, such as a password.
	 */
	public static record AdministratorField(String name, String label, boolean isSecret) {
	}

	/**
	 * A way the live application has of making an administrator.
	 *
	 * @param id            Id, such as <code>google</code>.
	 * @param label         What the person reads.
	 * @param signInAddress Address to sign in at in the web window, or
	 *                      <code>null</code> when made from its fields.
	 * @param fields        {@link AdministratorField} instances to type.
	 */
	public static record AdministratorWay(String id, String label, String signInAddress,
			List<AdministratorField> fields) {
	}

	/**
	 * Lists the ways the live application has of making an administrator, as
	 * the parts that sign people in declared them.
	 *
	 * @return {@link AdministratorWay} instances, in the order declared, or
	 *         <code>null</code> when the application is not deployed.
	 * @throws Exception If fails to read them.
	 */
	public List<AdministratorWay> administratorWays() throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		AfterDeploymentContext deployed = this.deployedContext(manifest);
		if (deployed == null) {
			return null;
		}
		String address = this.address(manifest);
		List<AdministratorWay> ways = new ArrayList<>();
		for (net.officefloor.cloud.cloudformation.AdministratorWay way : manifest.administratorWays) {
			List<AdministratorField> fields = new ArrayList<>();
			if (way.getSignInPath() == null) {
				for (AfterDeploymentAsk ask : this.administratorWork(manifest, way).getAsks(deployed)) {
					fields.add(new AdministratorField(ask.getName(), ask.getQuestion(), ask.isSecret()));
				}
			}
			String signIn = (way.getSignInPath() == null) || (address == null) ? null
					: (address.endsWith("/") ? address.substring(0, address.length() - 1) : address)
							+ way.getSignInPath();
			ways.add(new AdministratorWay(way.getId(), way.getLabel(), signIn, List.copyOf(fields)));
		}
		return ways;
	}

	/**
	 * Outcome of making an administrator.
	 */
	public static enum AdministratorMade {

		/**
		 * Made an administrator.
		 */
		added,

		/**
		 * No one is signed in to the live application with the cookies given.
		 */
		not_signed_in,

		/**
		 * The application has no such way.
		 */
		no_such_way,

		/**
		 * The application is not deployed.
		 */
		not_deployed
	}

	/**
	 * Makes an administrator of the live application by a way it has. A way
	 * signing in through the web window finds the person by the session of the
	 * cookies given, only read. Answers and cookies are never logged.
	 *
	 * @param id      Id of the way.
	 * @param answers Answers to its fields.
	 * @param cookies Cookies of the live application in the web window.
	 * @return {@link AdministratorMade}.
	 * @throws IllegalArgumentException If an answer is not valid, saying why and
	 *                                  never quoting it.
	 * @throws Exception                If fails to make the administrator.
	 */
	public AdministratorMade addAdministrator(String id, Map<String, String> answers, Map<String, String> cookies)
			throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		net.officefloor.cloud.cloudformation.AdministratorWay way = manifest.administratorWays.stream()
				.filter((candidate) -> candidate.getId().equals(id)).findFirst().orElse(null);
		if (way == null) {
			return AdministratorMade.no_such_way;
		}
		AfterDeploymentContext deployed = this.deployedContext(manifest);
		if (deployed == null) {
			return AdministratorMade.not_deployed;
		}
		AfterDeploymentWork work = this.administratorWork(manifest, way);

		// Who signed in, else what was typed
		Map<String, String> given = new HashMap<>();
		if (way.getSignInPath() != null) {
			java.util.Optional<SessionLookupType.SignedIn> signedIn = java.util.Optional.empty();
			for (SessionLookup lookup : manifest.sessionLookups) {
				try (SessionLookupType.Sessions sessions = lookup.open(deployed)) {
					signedIn = sessions.signedIn((cookies == null) ? Map.of() : cookies);
				}
				if (signedIn.isPresent()) {
					break;
				}
			}
			if (signedIn.isEmpty()) {
				return AdministratorMade.not_signed_in;
			}
			given.put(net.officefloor.cloud.cloudformation.AdministratorWay.SIGNED_IN_ANSWER, signedIn.get().user());
		} else {
			for (AfterDeploymentAsk ask : work.getAsks(deployed)) {
				String answer = (answers == null) ? null : answers.get(ask.getName());
				if ((answer == null) || answer.isEmpty()) {
					answer = ask.getDefaultAnswer();
				}
				String problem = (answer == null) ? "Nothing was typed" : ask.check(answer);
				if (problem != null) {
					throw new IllegalArgumentException(ask.getQuestion() + ": " + problem);
				}
				given.put(ask.getName(), answer);
			}
		}
		this.configuration.progress.accept("Making an administrator by " + way.getLabel());
		work.run(this.context(manifest, this.mainOutputs(manifest), this.address(manifest), given));
		return AdministratorMade.added;
	}

	/**
	 * Obtains the work making an administrator by a way.
	 */
	private AfterDeploymentWork administratorWork(Manifest manifest,
			net.officefloor.cloud.cloudformation.AdministratorWay way) {
		return manifest.afterDeployments.stream().filter((candidate) -> way.getWork().equals(candidate.getType()))
				.findFirst()
				.orElseThrow(() -> new IllegalStateException(
						this.configuration.application + " has no work of type " + way.getWork()))
				.with(way.getSettings());
	}

	/**
	 * Asks the person what the work after deployment needs, checking each
	 * answer before anything is changed. Answers are never logged.
	 */
	private Map<String, String> ask(List<AfterDeploymentWork> works, AfterDeploymentContext deployed)
			throws Exception {
		Map<String, String> answers = new HashMap<>();
		for (AfterDeploymentWork work : works) {
			for (AfterDeploymentAsk ask : ofDeployed(deployed, work::getAsks, () -> work.getAsks(null))) {
				if (answers.containsKey(ask.getName())) {
					continue; // asked once only
				}
				String answer = this.configuration.answers.apply(ask).filter((value) -> !value.isEmpty())
						.orElse(ask.getDefaultAnswer());
				if (answer == null) {
					this.unanswered.add(ask.getName());
					continue;
				}
				String problem = ask.check(answer);
				if (problem != null) {
					throw new IllegalArgumentException(ask.getQuestion() + ": " + problem);
				}
				answers.put(ask.getName(), answer);
			}
		}
		return answers;
	}

	/**
	 * What a work after deployment says of what is deployed.
	 */
	@FunctionalInterface
	private interface OfDeployed<T> {
		T of(AfterDeploymentContext deployed) throws Exception;
	}

	/**
	 * Asks a work after deployment of what is deployed. A part added since, or
	 * added again once taken away, finds none of its settings in the stack as
	 * deployed, so is not yet deployed, as on the first deploy.
	 *
	 * @param notDeployed What the work gives when its part is not yet deployed.
	 */
	private static <T> T ofDeployed(AfterDeploymentContext deployed, OfDeployed<T> of,
			java.util.concurrent.Callable<T> notDeployed) throws Exception {
		try {
			return of.of(deployed);
		} catch (IllegalStateException ex) {
			if ((deployed == null) || (ex.getMessage() == null) || !ex.getMessage().startsWith(NO_SETTING)) {
				throw ex;
			}
			return notDeployed.call();
		}
	}

	/**
	 * Obtains the outputs of the application's main stack, as deployed.
	 */
	private Map<String, String> mainOutputs(Manifest manifest) {
		for (Manifest.Stack stack : manifest.stacks) {
			if (CloudFormationTemplate.MAIN_STACK.equals(stack.key)) {
				return this.existingOutputs(this.region(stack), stackName(this.configuration.application, stack.key));
			}
		}
		return Map.of();
	}

	/**
	 * Obtains the application's address, as deployed.
	 */
	private String address(Manifest manifest) {
		String address = this.mainOutputs(manifest).get(FrontDoor.ADDRESS_OUTPUT);
		if ((address == null) && this.isEmulator() && (this.configuration.emulatorAddress != null)
				&& !this.mainOutputs(manifest).isEmpty()) {
			return this.configuration.emulatorAddress; // served by a stand in, as AWS Emulator has no hosting
		}
		return address;
	}

	/**
	 * What is deployed of the application.
	 *
	 * @param isDeployed Whether deployed.
	 * @param address    Address of the application, or <code>null</code> if
	 *                   not deployed or it has none.
	 * @param unanswered What the work after deployment would still ask, such
	 *                   as <code>administrator.password</code>, or
	 *                   <code>null</code> if not asked for.
	 * @param isAdministratorNeeded Whether the application has a way of signing
	 *                   in, by password or through a provider such as Google,
	 *                   and no administrator yet, or <code>null</code> if not
	 *                   asked for.
	 */
	public static record Deployed(boolean isDeployed, String address, List<String> unanswered,
			Boolean isAdministratorNeeded) {
	}

	/**
	 * Obtains what is deployed of the application, as the pipeline deployed it,
	 * so what deploying found is known on this computer too. Its work after
	 * deployment is not run, only asked what it still needs, which may need
	 * more rights than reading the stacks, such as Cognito's to read the users.
	 *
	 * @param isAsked Whether to find what the work after deployment would ask.
	 * @return {@link Deployed}.
	 * @throws Exception If fails to read.
	 */
	public Deployed deployed(boolean isAsked) throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		AfterDeploymentContext deployed = this.deployedContext(manifest);
		if (deployed == null) {
			return new Deployed(false, null, isAsked ? List.of() : null, isAsked ? false : null);
		}
		List<String> unanswered = null;
		if (isAsked) {
			unanswered = new ArrayList<>();
			for (AfterDeploymentWork work : manifest.afterDeployments) {
				for (AfterDeploymentAsk ask : ofDeployed(deployed, work::getAsks, () -> work.getAsks(null))) {
					if ((ask.getDefaultAnswer() == null) && !unanswered.contains(ask.getName())) {
						unanswered.add(ask.getName());
					}
				}
			}
		}
		Boolean isAdministratorNeeded = null;
		if (isAsked) {
			// Needed only while it has a way of signing in, any way, and no administrator
			isAdministratorNeeded = false;
			if (!manifest.administratorWays.isEmpty()) {
				for (AfterDeploymentWork work : manifest.afterDeployments) {
					if (Boolean.TRUE.equals(ofDeployed(deployed, work::isAdministratorNeeded, () -> null))) {
						isAdministratorNeeded = true;
						break;
					}
				}
			}
		}
		return new Deployed(true, this.address(manifest), unanswered, isAdministratorNeeded);
	}

	/**
	 * Reads what the work after deployment keeps in AWS, only reading, such as
	 * the migrations applied to the database, so a release can be checked
	 * against what is live. Work keeping nothing to read is left out.
	 *
	 * @return What each work keeps, or <code>null</code> if the application is
	 *         not yet deployed.
	 * @throws Exception If fails to read.
	 */
	public List<Map<String, Object>> read() throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		AfterDeploymentContext deployed = this.deployedContext(manifest);
		if (deployed == null) {
			return null;
		}
		List<Map<String, Object>> kept = new ArrayList<>();
		for (AfterDeploymentWork work : manifest.afterDeployments) {
			Map<String, Object> read = work.read(deployed);
			if (read != null) {
				kept.add(read);
			}
		}
		return kept;
	}

	/*
	 * ======================= Save and restore =============================
	 */

	/**
	 * File of a save holding every branch of the code's repository.
	 */
	public static final String CODE_BUNDLE = "code.bundle";

	/**
	 * Start of the message when the stack gives no value for a setting, such as
	 * of a part added since what is deployed.
	 */
	private static final String NO_SETTING = "Stack gave no value for setting ";

	/**
	 * Folder of a save holding each part's data, as seed data.
	 */
	public static final String SAVED_DATA = "seed";

	/**
	 * File of a save naming each secret the person gave, a line of each, never
	 * its value, so a restore asks for them again.
	 */
	public static final String SAVED_SECRETS = "secrets.txt";

	/**
	 * File of a save naming what was in AWS: a line <code>operations</code>
	 * when the release pipeline was set up, and <code>deployed</code> when the
	 * application was deployed.
	 */
	public static final String SAVED_STATE = "saved.txt";

	/**
	 * What a save says was in AWS.
	 *
	 * @param isOperations Whether the release pipeline was set up.
	 * @param isDeployed   Whether the application was deployed.
	 */
	public static record Saved(boolean isOperations, boolean isDeployed) {
	}

	/**
	 * Reads what a save says was in AWS.
	 *
	 * @param saved Folder saved into.
	 * @return {@link Saved}.
	 * @throws IOException If fails to read.
	 */
	public static Saved saved(Path saved) throws IOException {
		Path file = saved.resolve(SAVED_STATE);
		List<String> lines = Files.isRegularFile(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
		return new Saved(lines.contains("operations"), lines.contains("deployed"));
	}

	/**
	 * Saves what is deployed: every branch of the code's repository, each
	 * part's data as seed data, and the names of the secrets the person gave,
	 * never a secret's value or a password. What the code makes again, such as
	 * the stacks and the pipeline, is not saved.
	 *
	 * @param saved Folder to save into.
	 * @throws Exception If fails.
	 */
	public void save(Path saved) throws Exception {
		this.saveCode(saved);
		this.saveData(saved);
	}

	/**
	 * Saves every branch of the code's repository, including any another
	 * computer pushed. Nothing is saved when there is no repository.
	 *
	 * @param saved Folder to save into.
	 * @return <code>true</code> if saved.
	 * @throws Exception If fails.
	 */
	public boolean saveCode(Path saved) throws Exception {
		Files.createDirectories(saved);
		URI repository = this.repository();
		if (repository != null) {
			this.configuration.progress.accept("Saving the code of " + this.configuration.application);
			CodePush.Result bundled = CodePush.bundle(saved.resolve(CODE_BUNDLE), repository,
					this.configuration.region, this.configuration.access.getCredentials().resolveCredentials(),
					this.configuration.access.getCertificate().orElse(null));
			if ((bundled.status() != CodePush.Status.FETCHED) && (bundled.status() != CodePush.Status.NOT_FOUND)) {
				throw new IllegalStateException("The code could not be saved: " + bundled.output());
			}
			return bundled.status() == CodePush.Status.FETCHED;
		}
		return false;
	}

	/**
	 * Saves each part's data as seed data, with what was in AWS, and the names
	 * of the secrets the person gave, never a secret's value or a password.
	 *
	 * @param saved Folder to save into.
	 * @throws Exception If fails.
	 */
	public void saveData(Path saved) throws Exception {
		Files.createDirectories(saved);
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		AfterDeploymentContext deployed = this.deployedContext(manifest);
		List<String> state = new ArrayList<>();
		if (this.operationsStatus() != Operations.Status.none) {
			state.add("operations");
		}
		if (deployed != null) {
			state.add("deployed");
		}
		Files.writeString(saved.resolve(SAVED_STATE), state.isEmpty() ? "" : String.join("\n", state) + "\n",
				StandardCharsets.UTF_8);
		if (deployed == null) {
			return; // nothing deployed, so no data
		}
		Path data = saved.resolve(SAVED_DATA);
		for (Seed seed : manifest.seeds) {
			this.configuration.progress.accept("Saving " + seed.getId());
			try {
				seed.saveData(data, deployed);
			} catch (IllegalStateException ex) {
				if ((ex.getMessage() == null) || !ex.getMessage().startsWith(NO_SETTING)) {
					throw ex;
				}
				// Added since what is deployed, so nothing of it to save
				this.configuration.progress.accept("Not saving " + seed.getId() + ", as it is not deployed");
			}
		}
		List<String> given = new ArrayList<>();
		for (ProvidedSecret secret : this.providedSecrets()) {
			if (secret.isInAws()) {
				given.add(secret.name());
			}
		}
		Files.writeString(saved.resolve(SAVED_SECRETS), given.isEmpty() ? "" : String.join("\n", given) + "\n",
				StandardCharsets.UTF_8);
	}

	/**
	 * Names the secrets a save says the person gave, so a restore asks for
	 * them again.
	 *
	 * @param saved Folder saved into.
	 * @return Names of the secrets.
	 * @throws IOException If fails to read.
	 */
	public static List<String> savedSecrets(Path saved) throws IOException {
		Path file = saved.resolve(SAVED_SECRETS);
		return Files.isRegularFile(file)
				? Files.readAllLines(file, StandardCharsets.UTF_8).stream().filter((line) -> !line.isBlank()).toList()
				: List.of();
	}

	/**
	 * Restores the code's repository of a save, making it when not in the
	 * account, with every branch saved. Nothing is done when the save has no
	 * code.
	 *
	 * @param saved Folder saved into.
	 * @return <code>true</code> if restored, <code>false</code> if the save has
	 *         no code.
	 * @throws Exception If fails.
	 */
	public boolean restoreCode(Path saved) throws Exception {
		Path bundle = saved.resolve(CODE_BUNDLE);
		if (!Files.isRegularFile(bundle)) {
			return false;
		}
		this.ensureRepository();
		this.configuration.progress.accept("Restoring the code of " + this.configuration.application);
		CodePush.Result pushed = CodePush.pushBundle(bundle, this.repository(), this.configuration.region,
				this.configuration.access.getCredentials().resolveCredentials(),
				this.configuration.access.getCertificate().orElse(null));
		if (pushed.status() != CodePush.Status.PUSHED) {
			throw new IllegalStateException("The code could not be restored: " + pushed.output());
		}
		return true;
	}

	/**
	 * Restores each part's data of a save into what was just deployed. What was
	 * never saved, such as a user's password, comes from the answers.
	 *
	 * @param saved   Folder saved into.
	 * @param answers Answer of each name, or empty when not given.
	 * @throws Exception If fails, or nothing is deployed.
	 */
	public void restoreData(Path saved, Function<String, Optional<String>> answers) throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		Map<String, String> outputs = this.mainOutputs(manifest);
		if (outputs.isEmpty()) {
			throw new IllegalStateException("Nothing is deployed to restore into");
		}
		AfterDeploymentContext deployed = this.context(manifest, outputs, outputs.get(FrontDoor.ADDRESS_OUTPUT),
				answers);
		Path data = saved.resolve(SAVED_DATA);
		for (Seed seed : manifest.seeds) {
			this.configuration.progress.accept("Restoring " + seed.getId());
			seed.restoreData(data, deployed);
		}
	}

	/**
	 * Waits for the pipeline's run of a commit to end.
	 *
	 * @param commit  Commit the run deploys.
	 * @param timeout Longest to wait.
	 * @return {@link Operations.Run} it ended with.
	 * @throws InterruptedException If interrupted.
	 */
	public Operations.Run awaitRun(String commit, Duration timeout) throws InterruptedException {
		long end = System.currentTimeMillis() + timeout.toMillis();
		Operations.Run run;
		do {
			run = this.run(commit).run();
			if ((run != Operations.Run.running) && (run != Operations.Run.none)) {
				return run;
			}
			Thread.sleep(this.configuration.pollInterval.toMillis());
		} while (System.currentTimeMillis() < end);
		return run;
	}

	/**
	 * Creates the {@link AfterDeploymentContext} of what is already deployed.
	 *
	 * @return {@link AfterDeploymentContext}, or <code>null</code> if the
	 *         application is not yet deployed.
	 */
	private AfterDeploymentContext deployedContext(Manifest manifest) {
		Map<String, String> outputs = this.mainOutputs(manifest);
		return outputs.isEmpty() ? null
				: this.context(manifest, outputs, outputs.get(FrontDoor.ADDRESS_OUTPUT), Map.of());
	}

	/**
	 * Obtains the values a stack is given from the outputs of those before it.
	 *
	 * @param used Parameters the stack has, or <code>null</code> for all.
	 */
	private static Map<String, String> inputs(Manifest.Stack stack, Map<String, Map<String, String>> outputs,
			Set<String> used) {
		Map<String, String> given = new LinkedHashMap<>();
		for (Map<String, String> input : stack.inputs) {
			if ((used != null) && !used.contains(input.get("Parameter"))) {
				continue;
			}
			String value = outputs.getOrDefault(input.get("Stack"), Map.of()).get(input.get("Output"));
			if (value == null) {
				throw new IllegalStateException("Stack " + input.get("Stack") + " gave no output " + input.get("Output")
						+ " for " + stack.key);
			}
			given.put(input.get("Parameter"), value);
		}
		return given;
	}

	/**
	 * Obtains what makes the parts of <code>us-east-1</code> without a stack, for
	 * an application with no stack there already.
	 *
	 * @return {@link EdgeParts}, or empty when its stacks are used.
	 */
	private Optional<EdgeParts> edgeParts(Manifest manifest) {
		if (this.configuration.edgeParts != null) {
			return Optional.of(this.configuration.edgeParts);
		}
		if (this.isEmulator() || manifest.stacks.stream().noneMatch((stack) -> EdgeParts.isEdge(stack.key))
				|| isEdgeStack(this.configuration.access, this.configuration.application)) {
			return Optional.empty();
		}
		return Optional.of(EdgeParts.of(this.configuration.access, this.configuration.progress,
				this.configuration.pollInterval, this.configuration.stackTimeout));
	}

	/**
	 * Indicates whether the application has a stack in <code>us-east-1</code>. It
	 * has none where the account's organisation refuses CloudFormation there.
	 */
	static boolean isEdgeStack(AwsAccess access, String application) {
		try (CloudFormationClient cloudFormation = access.configure(CloudFormationClient.builder(), EdgeParts.REGION)
				.build()) {
			for (String key : List.of(FrontDoor.EDGE_FIRST_STACK, FrontDoor.EDGE_LAST_STACK)) {
				if (describe(cloudFormation, stackName(application, key)) != null) {
					return true;
				}
			}
			return false;
		} catch (CloudFormationException ex) {
			if (EdgeParts.isRefusedByOrganisation(ex)) {
				return false;
			}
			throw ex;
		}
	}

	private Region region(Manifest.Stack stack) {
		return (stack.region == null) ? this.configuration.region : Region.of(stack.region);
	}

	private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> C client(B builder, Region region) {
		return this.configuration.access.configure(builder, region).build();
	}

	private boolean isEmulator() {
		return this.configuration.access.getEndpoint().isPresent();
	}

	private S3Client s3() {
		return this.client(S3Client.builder().forcePathStyle(this.isEmulator()), this.configuration.region);
	}

	/**
	 * Checks every component to upload has its artifact, before changing
	 * anything.
	 */
	private void checkArtifacts(Manifest manifest) {
		for (Upload upload : manifest.uploads) {
			Path artifact = this.configuration.artifacts.get(upload.getComponent());
			boolean isFolder = Upload.FILES.equals(upload.getType());
			if ((artifact == null) || (isFolder ? !Files.isDirectory(artifact) : !Files.isRegularFile(artifact))) {
				throw new IllegalStateException("No built " + (isFolder ? "folder" : "code archive")
						+ " given for component " + upload.getComponent() + ". Build it first");
			}
		}
	}

	/**
	 * Checks every secret to provide is given or already kept, before changing
	 * anything.
	 */
	/**
	 * A secret the application reads that is given, such as a provider's client
	 * secret, and whether it is in AWS. Never its value.
	 *
	 * @param name        Name, under the secrets path.
	 * @param description What it is, in plain words.
	 * @param isInAws     Whether it is in AWS.
	 */
	public static record ProvidedSecret(String name, String description, boolean isInAws) {
	}

	/**
	 * Obtains each provided secret the application reads, and whether it is in
	 * AWS, reading only whether each is there, never its value.
	 *
	 * @return {@link ProvidedSecret} instances.
	 * @throws Exception If fails to read.
	 */
	public List<ProvidedSecret> providedSecrets() throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		List<ProvidedSecret> provided = new ArrayList<>();
		List<Manifest.Secret> secrets = manifest.secrets.stream()
				.filter((secret) -> secret.source == CloudFormationTemplate.SecretSource.PROVIDED).toList();
		if (secrets.isEmpty()) {
			return provided;
		}
		try (SsmClient ssm = this.client(SsmClient.builder(), this.configuration.region)) {
			for (Manifest.Secret secret : secrets) {
				provided.add(new ProvidedSecret(secret.name, secret.description,
						isParameter(ssm, manifest.parameterName(secret.name))));
			}
		}
		return provided;
	}

	/**
	 * Saves provided secrets straight to AWS, such as those the person gives as
	 * the release goes live. Only secrets the application reads are saved.
	 * Values are never logged.
	 *
	 * @param values Value of each secret, by its name.
	 * @throws IllegalArgumentException If the application reads no provided
	 *                                  secret of a name, naming it, with nothing
	 *                                  saved.
	 * @throws Exception                If fails to save.
	 */
	public void provideSecrets(Map<String, String> values) throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		List<String> undeclared = new ArrayList<>();
		for (String name : values.keySet()) {
			if (manifest.secrets.stream().noneMatch((secret) -> secret.name.equals(name)
					&& (secret.source == CloudFormationTemplate.SecretSource.PROVIDED))) {
				undeclared.add(name);
			}
		}
		if (!undeclared.isEmpty()) {
			throw new IllegalArgumentException("The application reads no secret " + String.join(", ", undeclared));
		}
		try (SsmClient ssm = this.client(SsmClient.builder(), this.configuration.region)) {
			for (Map.Entry<String, String> secret : values.entrySet()) {
				this.configuration.progress.accept("Saving secret " + secret.getKey());
				ssm.putParameter((request) -> request.name(manifest.parameterName(secret.getKey()))
						.type(ParameterType.SECURE_STRING).value(secret.getValue()).overwrite(true));
			}
		}
	}

	/**
	 * Writes a new made up value of each provided secret a component makes up
	 * for running locally, such as a provider's client secret, so nothing real is
	 * needed until released, and nothing is kept between runs. Values are never
	 * logged.
	 */
	private void writeLocalSecrets(Manifest manifest) {
		List<Manifest.Secret> local = manifest.secrets.stream()
				.filter((secret) -> (secret.source == CloudFormationTemplate.SecretSource.PROVIDED)
						&& (secret.local != null))
				.toList();
		if (local.isEmpty()) {
			return;
		}
		try (SsmClient ssm = this.client(SsmClient.builder(), this.configuration.region)) {
			for (Manifest.Secret secret : local) {
				this.configuration.progress.accept("Making up secret " + secret.name + " for running locally");
				String value = secret.local.make();
				ssm.putParameter((request) -> request.name(manifest.parameterName(secret.name))
						.type(ParameterType.SECURE_STRING).value(value).overwrite(true));
			}
		}
	}

	private void checkProvidedSecrets(Manifest manifest) {
		List<String> missing = new ArrayList<>();
		try (SsmClient ssm = this.client(SsmClient.builder(), this.configuration.region)) {
			for (Manifest.Secret secret : manifest.secrets) {
				if ((secret.source == CloudFormationTemplate.SecretSource.PROVIDED)
						&& this.configuration.providedSecrets.apply(secret.name).isEmpty()
						&& !isParameter(ssm, manifest.parameterName(secret.name))) {
					missing.add(secret.name + " (" + secret.description + ")");
				}
			}
		}
		if (!missing.isEmpty()) {
			throw new IllegalStateException("Secrets must be provided: " + String.join(", ", missing));
		}
	}

	private static boolean isParameter(SsmClient ssm, String name) {
		try {
			ssm.getParameter((request) -> request.name(name));
			return true;
		} catch (ParameterNotFoundException ex) {
			return false;
		}
	}

	/**
	 * Ensures the stack holding the uploaded code exists.
	 *
	 * @return Name of its bucket.
	 */
	private String ensureCodeBucket() throws Exception {
		Map<String, Object> bucket = new LinkedHashMap<>();
		bucket.put("Type", "AWS::S3::Bucket");
		bucket.put("Properties", Map.of("PublicAccessBlockConfiguration",
				Map.of("BlockPublicAcls", true, "BlockPublicPolicy", true, "IgnorePublicAcls", true,
						"RestrictPublicBuckets", true),
				"OwnershipControls", Map.of("Rules", List.of(Map.of("ObjectOwnership", "BucketOwnerEnforced"))),
				"BucketEncryption", Map.of("ServerSideEncryptionConfiguration",
						List.of(Map.of("ServerSideEncryptionByDefault", Map.of("SSEAlgorithm", "AES256")))),
				"LifecycleConfiguration", Map.of("Rules", List.of(Map.of("Id", "abort-unfinished-uploads", "Status",
						"Enabled", "AbortIncompleteMultipartUpload", Map.of("DaysAfterInitiation", 1))))));
		Map<String, Object> policy = Map.of("Type", "AWS::S3::BucketPolicy", "Properties", Map.of("Bucket",
				Map.of("Ref", "CodeBucket"), "PolicyDocument",
				Map.of("Version", "2012-10-17", "Statement",
						List.of(Map.of("Sid", "TlsOnly", "Effect", "Deny", "Principal", "*", "Action", "s3:*",
								"Resource",
								List.of(Map.of("Fn::GetAtt", List.of("CodeBucket", "Arn")),
										Map.of("Fn::Sub", "${CodeBucket.Arn}/*")),
								"Condition", Map.of("Bool", Map.of("aws:SecureTransport", "false")))))));
		Map<String, Object> template = new LinkedHashMap<>();
		template.put("AWSTemplateFormatVersion", "2010-09-09");
		template.put("Description", "Code uploaded for " + this.configuration.application + " by OfficeBuild");
		template.put("Resources", Map.of("CodeBucket", bucket, "CodeBucketPolicy", policy));
		template.put("Outputs", Map.of(CODE_BUCKET_OUTPUT, Map.of("Value", Map.of("Ref", "CodeBucket"))));
		String body = new ObjectMapper().writeValueAsString(template);
		Map<String, String> outputs = this.deployStack(this.configuration.region,
				codeStackName(this.configuration.application), body, Map.of(), null);
		return outputs.get(CODE_BUCKET_OUTPUT);
	}

	/**
	 * Size of each part of a large upload. S3 takes up to 5 GB at once, though
	 * AWS Emulator takes less, so code larger than this is uploaded in parts, as
	 * S3 recommends for large objects.
	 */
	static final int UPLOAD_PART_SIZE = 8 * 1024 * 1024;

	/**
	 * Uploads code, in parts when large.
	 *
	 * @param s3      {@link S3Client}.
	 * @param bucket  Bucket.
	 * @param key     Key.
	 * @param archive Archive of the code.
	 * @throws IOException If fails to read the archive.
	 */
	static void upload(S3Client s3, String bucket, String key, Path archive) throws IOException {
		long size = Files.size(archive);
		if (size <= UPLOAD_PART_SIZE) {
			s3.putObject((request) -> request.bucket(bucket).key(key).contentType("application/zip"),
					RequestBody.fromFile(archive));
			return;
		}
		String uploadId = s3.createMultipartUpload((request) -> request.bucket(bucket).key(key)
				.contentType("application/zip")).uploadId();
		try (java.io.InputStream input = Files.newInputStream(archive)) {
			List<CompletedPart> parts = new ArrayList<>();
			for (int number = 1;; number++) {
				byte[] part = input.readNBytes(UPLOAD_PART_SIZE);
				if (part.length == 0) {
					break;
				}
				int partNumber = number;
				String eTag = s3.uploadPart((request) -> request.bucket(bucket).key(key).uploadId(uploadId)
						.partNumber(partNumber), RequestBody.fromBytes(part)).eTag();
				parts.add(CompletedPart.builder().partNumber(partNumber).eTag(eTag).build());
			}
			s3.completeMultipartUpload((request) -> request.bucket(bucket).key(key).uploadId(uploadId)
					.multipartUpload((upload) -> upload.parts(parts)));
		} catch (IOException | RuntimeException ex) {
			s3.abortMultipartUpload((request) -> request.bucket(bucket).key(key).uploadId(uploadId));
			throw ex;
		}
	}

	/**
	 * Uploads a component's code archive, named by its content, so a change of
	 * code changes the stack.
	 *
	 * @return Key of the code.
	 */
	private String uploadCode(String bucket, String component) throws Exception {
		Path archive = this.configuration.artifacts.get(component);
		String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(archive)));
		String key = "code/" + component + "/" + hash + ".zip";
		try (S3Client s3 = this.s3()) {
			try {
				s3.headObject((request) -> request.bucket(bucket).key(key));
				this.configuration.progress.accept("Code of " + component + " already uploaded");
			} catch (NoSuchKeyException ex) {
				this.configuration.progress.accept("Uploading code of " + component);
				upload(s3, bucket, key, archive);
			} catch (software.amazon.awssdk.services.s3.model.S3Exception ex) {
				if (ex.statusCode() != 404) {
					throw ex;
				}
				this.configuration.progress.accept("Uploading code of " + component);
				upload(s3, bucket, key, archive);
			}
		}
		return key;
	}

	/**
	 * Obtains the outputs of a stack, if it exists.
	 */
	private Map<String, String> existingOutputs(Region region, String name) {
		try (CloudFormationClient cloudFormation = this.client(CloudFormationClient.builder(), region)) {
			software.amazon.awssdk.services.cloudformation.model.Stack stack = describe(cloudFormation, name);
			return (stack == null) ? Map.of() : outputs(stack);
		}
	}

	static software.amazon.awssdk.services.cloudformation.model.Stack describe(
			CloudFormationClient cloudFormation, String name) {
		try {
			List<software.amazon.awssdk.services.cloudformation.model.Stack> stacks = cloudFormation
					.describeStacks((request) -> request.stackName(name)).stacks();
			return stacks.isEmpty() ? null : stacks.get(0);
		} catch (CloudFormationException ex) {
			if (String.valueOf(ex.getMessage()).contains("does not exist")) {
				return null;
			}
			throw ex;
		}
	}

	private static Map<String, String> outputs(software.amazon.awssdk.services.cloudformation.model.Stack stack) {
		Map<String, String> outputs = new LinkedHashMap<>();
		for (Output output : stack.outputs()) {
			outputs.put(output.outputKey(), output.outputValue());
		}
		return outputs;
	}

	/**
	 * Gives every role of a template the permissions boundary.
	 *
	 * @param templateBody Template.
	 * @param boundary     ARN of the managed policy.
	 * @return Template, each role carrying the boundary.
	 */
	static String withBoundary(String templateBody, String boundary) {
		ObjectMapper mapper = new ObjectMapper();
		ObjectNode template = (ObjectNode) mapper.readTree(templateBody);
		boolean changed = false;
		for (JsonNode resource : template.path("Resources")) {
			if ("AWS::IAM::Role".equals(resource.path("Type").asString())) {
				JsonNode properties = resource.path("Properties");
				if (properties.isObject()) {
					((ObjectNode) properties).put("PermissionsBoundary", boundary);
				} else {
					((ObjectNode) resource).putObject("Properties")
							.put("PermissionsBoundary", boundary);
				}
				changed = true;
			}
		}
		return changed ? mapper.writeValueAsString(template) : templateBody;
	}

	/**
	 * Length of what CloudFormation ends the names it makes with.
	 */
	private static final int GENERATED_SUFFIX = 12;

	/**
	 * Names each bucket and role whose name CloudFormation would cut short, so
	 * every one begins with the whole of the application's name. The deploy
	 * role, the build and the boundary are allowed only those that do.
	 * CloudFormation cuts the stack's name to fit, so a long application name
	 * would lose its end. One already deployed keeps the name it has, as another
	 * name would replace it, with what it holds.
	 *
	 * @param templateBody Template.
	 * @param deployedBody Template deployed, or <code>null</code> if none.
	 * @param stack        Name of the stack.
	 * @param application  Name of the application.
	 * @return Template, with those names.
	 */
	static String withFullNames(String templateBody, String deployedBody, String stack, String application) {
		ObjectMapper mapper = new ObjectMapper();
		ObjectNode template = (ObjectNode) mapper.readTree(templateBody);
		JsonNode deployed = (deployedBody == null) ? mapper.createObjectNode()
				: mapper.readTree(deployedBody).path("Resources");
		boolean changed = false;
		for (Map.Entry<String, JsonNode> entry : template.path("Resources").properties()) {
			String id = entry.getKey();
			ObjectNode resource = (ObjectNode) entry.getValue();
			String property;
			int most;
			switch (resource.path("Type").asString("")) {
			case "AWS::S3::Bucket":
				property = "BucketName";
				most = 63;
				break;
			case "AWS::IAM::Role":
				property = "RoleName";
				most = 64;
				break;
			default:
				continue;
			}
			if (resource.path("Properties").has(property)
					|| ((stack.length() + 1 + id.length() + 1 + GENERATED_SUFFIX) <= most)) {
				continue;
			}
			String name;
			if (deployed.has(id)) {
				name = deployed.path(id).path("Properties").path(property).asString(null);
				if (name == null) {
					continue; // named by CloudFormation, so left so
				}
			} else {
				// Random, as a bucket's name is unique across every account
				String random = java.util.UUID.randomUUID().toString().replace("-", "").substring(0,
						GENERATED_SUFFIX);
				int left = most - application.length() - 1 - 1 - random.length();
				name = application + "-" + id.toLowerCase(Locale.ROOT).substring(0, Math.min(left, id.length())) + "-"
						+ random;
			}
			JsonNode properties = resource.path("Properties");
			(properties.isObject() ? (ObjectNode) properties : resource.putObject("Properties")).put(property, name);
			changed = true;
		}
		return changed ? mapper.writeValueAsString(template) : templateBody;
	}

	/**
	 * Deploys a stack through a change set.
	 *
	 * @return Outputs of the stack.
	 */
	private Map<String, String> deployStack(Region region, String name, String templateBody,
			Map<String, String> parameters, String codeBucket) throws Exception {
		return this.deployStack(region, name, templateBody, parameters, codeBucket, this.configuration.deployRole);
	}

	/**
	 * Deploys a stack through a change set, made with the role given.
	 *
	 * @param role ARN of the role CloudFormation takes, or <code>null</code> for
	 *             the caller's own rights.
	 * @return Outputs of the stack.
	 */
	private Map<String, String> deployStack(Region region, String name, String deployingBody,
			Map<String, String> parameters, String codeBucket, String role) throws Exception {
		try (CloudFormationClient cloudFormation = this.client(CloudFormationClient.builder(), region)) {

			// A stack that failed to be created, or whose change set was never run,
			// cannot be updated, so starts again
			software.amazon.awssdk.services.cloudformation.model.Stack existing = describe(cloudFormation, name);
			if ((existing != null) && isChanging(existing.stackStatusAsString())) {
				this.configuration.progress.accept("Waiting for " + name + " to finish changing");
				existing = this.awaitStack(cloudFormation, name, false);
			}
			if ((existing != null) && FAILED_TO_CREATE.contains(existing.stackStatusAsString())) {
				this.configuration.progress.accept("Removing " + name + ", which failed to be created");
				cloudFormation.deleteStack((request) -> request.stackName(name).roleARN(role));
				this.awaitDeleted(cloudFormation, name);
				existing = null;
			}
			ChangeSetType type = (existing == null) ? ChangeSetType.CREATE : ChangeSetType.UPDATE;

			// What a component keeps, such as the people signed in, stays when the
			// component is taken away, so is carried forward as deployed. The
			// operations stack has no component, is YAML, and is made with the
			// person's own rights, so goes as it is
			String templateBody = deployingBody;
			if (!Operations.stackName(this.configuration.application).equals(name)) {
				String deployedBody = null;
				if (existing != null) {
					deployedBody = cloudFormation
							.getTemplate((request) -> request.stackName(name).templateStage(TemplateStage.ORIGINAL))
							.templateBody();
					templateBody = this.carryForwardKept(name, deployingBody, deployedBody);
				}
				templateBody = withFullNames(templateBody, deployedBody, name, this.configuration.application);
			}
			String body = templateBody;

			// Template, sent or uploaded if large
			String templateUrl = null;
			if ((body.length() > MAX_TEMPLATE_BODY) && (codeBucket != null)) {
				String key = "templates/" + name + "/"
						+ HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
								.digest(body.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
						+ ".json";
				try (S3Client s3 = this.s3()) {
					s3.putObject((request) -> request.bucket(codeBucket).key(key).contentType("application/json"),
							RequestBody.fromString(body));
					templateUrl = s3.utilities().getUrl((request) -> request.bucket(codeBucket).key(key)).toString();
				}
			}
			List<Parameter> given = new ArrayList<>();
			Set<String> deployedParameters = new HashSet<>();
			if (existing != null) {
				existing.parameters().forEach((parameter) -> deployedParameters.add(parameter.parameterKey()));
			}
			parameters.forEach((key, value) -> given.add(parameter(key, value, deployedParameters)));

			// The change set
			String changeSetName = "officecloud-" + Long.toString(System.currentTimeMillis(), 36);
			this.configuration.progress.accept((type == ChangeSetType.CREATE ? "Creating " : "Updating ") + name);
			String url = templateUrl;
			cloudFormation.createChangeSet((request) -> {
				request.stackName(name).changeSetName(changeSetName).changeSetType(type).parameters(given)
						.capabilities(Capability.CAPABILITY_IAM, Capability.CAPABILITY_NAMED_IAM)
						.roleARN(role);
				if (url != null) {
					request.templateURL(url);
				} else {
					request.templateBody(body);
				}
			});
			DescribeChangeSetResponse changeSet = this.awaitChangeSet(cloudFormation, name, changeSetName);
			if (changeSet.status() == ChangeSetStatus.FAILED) {
				String reason = String.valueOf(changeSet.statusReason());
				if (reason.contains("didn't contain changes") || reason.contains("No updates")) {
					cloudFormation.deleteChangeSet((request) -> request.stackName(name).changeSetName(changeSetName));
					this.configuration.progress.accept(name + " is unchanged");
					return outputs(describe(cloudFormation, name));
				}
				throw new IllegalStateException("Change set of " + name + " failed: " + reason);
			}

			// Make the changes, telling as each part is made
			Parts parts = new Parts(name, changeSet.changes().size(), changeSet.creationTime());
			cloudFormation.executeChangeSet((request) -> request.stackName(name).changeSetName(changeSetName));
			software.amazon.awssdk.services.cloudformation.model.Stack stack = this.awaitStack(cloudFormation, name,
					true, parts);
			return outputs(stack);
		}
	}

	/**
	 * Obtains a parameter to deploy with. A generated secret is made the first
	 * time, then kept by the stack, which never shows it, so it is never read
	 * back, saved elsewhere or logged.
	 *
	 * @param key      Parameter.
	 * @param value    Value, or {@link #GENERATED}.
	 * @param deployed Parameters the stack as deployed has.
	 * @return {@link Parameter}.
	 */
	private static Parameter parameter(String key, String value, Set<String> deployed) {
		Parameter.Builder parameter = Parameter.builder().parameterKey(key);
		if (value != GENERATED) {
			return parameter.parameterValue(value).build();
		}
		if (deployed.contains(key)) {
			return parameter.usePreviousValue(true).build();
		}
		byte[] secret = new byte[32];
		RANDOM.nextBytes(secret);
		return parameter.parameterValue(HexFormat.of().formatHex(secret)).build();
	}

	/**
	 * Carries forward each resource the stack as deployed keeps that the template
	 * no longer has, such as the user pool once signing in is taken away. See
	 * {@link KeptResources}.
	 *
	 * @return The template to deploy.
	 */
	private String carryForwardKept(String name, String templateBody, String deployedBody) {
		List<String> kept = new ArrayList<>();
		String carried = KeptResources.carryForward(name, templateBody, deployedBody, kept);
		for (String logicalId : kept) {
			this.configuration.progress
					.accept("Keeping " + logicalId + " of " + name + ", which is kept until the application is removed");
		}
		return carried;
	}

	private DescribeChangeSetResponse awaitChangeSet(CloudFormationClient cloudFormation, String name,
			String changeSetName) throws InterruptedException {
		long end = System.currentTimeMillis() + this.configuration.stackTimeout.toMillis();
		while (System.currentTimeMillis() < end) {
			DescribeChangeSetResponse changeSet = cloudFormation
					.describeChangeSet((request) -> request.stackName(name).changeSetName(changeSetName));
			if ((changeSet.status() == ChangeSetStatus.CREATE_COMPLETE)
					|| (changeSet.status() == ChangeSetStatus.FAILED)) {
				return changeSet;
			}
			Thread.sleep(this.configuration.pollInterval.toMillis());
		}
		throw new IllegalStateException("Change set of " + name + " was not ready in time");
	}

	/**
	 * Waits for a stack to finish changing.
	 *
	 * @param isDeploying Whether deploying, so anything but complete is a
	 *                    failure, with its reasons.
	 */
	private software.amazon.awssdk.services.cloudformation.model.Stack awaitStack(CloudFormationClient cloudFormation,
			String name, boolean isDeploying) throws InterruptedException {
		return this.awaitStack(cloudFormation, name, isDeploying, null);
	}

	/**
	 * Waits for a stack to finish changing, telling as each of its parts is made.
	 *
	 * @param isDeploying Whether deploying, so anything but complete is a
	 *                    failure, with its reasons.
	 * @param parts       {@link Parts} to tell, or <code>null</code>.
	 */
	private software.amazon.awssdk.services.cloudformation.model.Stack awaitStack(CloudFormationClient cloudFormation,
			String name, boolean isDeploying, Parts parts) throws InterruptedException {
		long end = System.currentTimeMillis() + this.configuration.stackTimeout.toMillis();
		while (System.currentTimeMillis() < end) {
			if (parts != null) {
				parts.tell(cloudFormation);
			}
			software.amazon.awssdk.services.cloudformation.model.Stack stack = describe(cloudFormation, name);
			String status = (stack == null) ? "DELETE_COMPLETE" : stack.stackStatusAsString();
			if (!status.endsWith("_IN_PROGRESS")) {
				if (isDeploying && !(status.equals("CREATE_COMPLETE") || status.equals("UPDATE_COMPLETE"))) {
					throw new IllegalStateException("Stack " + name + " " + status + failures(cloudFormation, name));
				}
				if (parts != null) {
					parts.tell(cloudFormation); // the parts made since last told
				}
				return stack;
			}
			Thread.sleep(this.configuration.pollInterval.toMillis());
		}
		throw new IllegalStateException("Stack " + name + " did not finish in time");
	}

	private void awaitDeleted(CloudFormationClient cloudFormation, String name) throws InterruptedException {
		software.amazon.awssdk.services.cloudformation.model.Stack stack = this.awaitStack(cloudFormation, name, false);
		if ((stack != null) && !"DELETE_COMPLETE".equals(stack.stackStatusAsString())) {
			throw new IllegalStateException(
					"Stack " + name + " " + stack.stackStatusAsString() + failures(cloudFormation, name));
		}
	}

	/**
	 * Obtains why a stack's resources failed, from its recent events.
	 */
	/**
	 * <p>
	 * Tells how many of a stack's parts are made, as
	 * <code>Made 3 of 12 parts of &lt;stack&gt;</code>, each time it changes, so
	 * a long wait, such as CloudFront's, is seen moving on.
	 * <p>
	 * A part is made once its event says it is complete since the change set was
	 * made. Events are read only for telling, so any failure to read them stops
	 * the telling, never the deploy.
	 */
	private final class Parts {

		private final String stack;

		private final int of;

		private final java.time.Instant since;

		private int told = -1;

		private boolean isTelling;

		private Parts(String stack, int of, java.time.Instant since) {
			this.stack = stack;
			this.of = of;
			this.since = since;
			this.isTelling = (of > 0) && (since != null);
		}

		private void tell(CloudFormationClient cloudFormation) {
			if (!this.isTelling) {
				return;
			}
			int done;
			try {
				java.util.Set<String> made = new java.util.HashSet<>();
				events: for (var page : cloudFormation
						.describeStackEventsPaginator((request) -> request.stackName(this.stack))) {
					for (StackEvent event : page.stackEvents()) {
						if ((event.timestamp() == null) || event.timestamp().isBefore(this.since)) {
							break events; // newest first, so the rest are older
						}
						String status = String.valueOf(event.resourceStatusAsString());
						if (!this.stack.equals(event.logicalResourceId()) && (status.equals("CREATE_COMPLETE")
								|| status.equals("UPDATE_COMPLETE") || status.equals("DELETE_COMPLETE"))) {
							made.add(event.logicalResourceId());
						}
					}
				}
				done = Math.min(made.size(), this.of);
			} catch (software.amazon.awssdk.core.exception.SdkException ex) {
				this.isTelling = false;
				return;
			}
			if (done != this.told) {
				this.told = done;
				Deployer.this.configuration.progress
						.accept("Made " + done + " of " + this.of + " parts of " + this.stack);
			}
		}
	}

	private static String failures(CloudFormationClient cloudFormation, String name) {
		StringBuilder reasons = new StringBuilder();
		try {
			for (StackEvent event : cloudFormation.describeStackEvents((request) -> request.stackName(name))
					.stackEvents()) {
				if (String.valueOf(event.resourceStatusAsString()).endsWith("_FAILED")) {
					reasons.append("\n  ").append(event.logicalResourceId()).append(": ")
							.append(event.resourceStatusReason());
				}
			}
		} catch (CloudFormationException ex) {
			// No events, such as once removed
		}
		return reasons.toString();
	}

	/**
	 * Writes the secrets the stacks cannot: keys made here, and those
	 * provided. Values are never logged.
	 */
	private void writeSecrets(Manifest manifest) {
		if (manifest.secrets.isEmpty()) {
			return;
		}
		try (SsmClient ssm = this.client(SsmClient.builder(), this.configuration.region)) {
			for (Manifest.Secret secret : manifest.secrets) {
				String name = manifest.parameterName(secret.name);
				switch (secret.source) {
				case GENERATED_KEY:
					if (!isParameter(ssm, name)) {
						this.configuration.progress.accept("Making secret " + secret.name);
						byte[] key = new byte[32];
						RANDOM.nextBytes(key);
						String value = Base64.getEncoder().encodeToString(key);
						ssm.putParameter((request) -> request.name(name).type(ParameterType.SECURE_STRING)
								.value(value).overwrite(false));
					}
					break;
				case PROVIDED:
					Optional<String> provided = this.configuration.providedSecrets.apply(secret.name);
					if (provided.isPresent()) {
						this.configuration.progress.accept("Writing provided secret " + secret.name);
						ssm.putParameter((request) -> request.name(name).type(ParameterType.SECURE_STRING)
								.value(provided.get()).overwrite(true));
					}
					break;
				case AFTER_DEPLOYMENT:
					break; // written by the work after deployment
				}
			}
		}
	}

	/**
	 * Creates the {@link AfterDeploymentContext} for the work after deployment.
	 */
	private AfterDeploymentContext context(Manifest manifest, Map<String, String> mainOutputs, String address,
			Map<String, String> answers) {
		return this.context(manifest, mainOutputs, address, (name) -> Optional.ofNullable(answers.get(name)));
	}

	/**
	 * Creates the {@link AfterDeploymentContext}, its answers found by name.
	 */
	private AfterDeploymentContext context(Manifest manifest, Map<String, String> mainOutputs, String address,
			Function<String, Optional<String>> answers) {
		Deployer deployer = this;
		return new AfterDeploymentContext() {

			@Override
			public String getSetting(String name) {
				if (FrontDoor.ORIGIN_SETTING.equals(name)) {
					if (address == null) {
						throw new IllegalStateException("Application has no address, as it is not behind CloudFront");
					}
					return address;
				}
				String value = mainOutputs.get(CloudFormationTemplate.settingOutput(name));
				if (value == null) {
					throw new IllegalStateException(NO_SETTING + name);
				}
				return value;
			}

			@Override
			public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder) {
				return deployer.configuration.access.configure(builder, deployer.configuration.region);
			}

			@Override
			public Optional<URI> getEndpoint() {
				return deployer.configuration.access.getEndpoint();
			}

			@Override
			public String readSecret(String name) {
				try (SsmClient ssm = deployer.client(SsmClient.builder(), deployer.configuration.region)) {
					return ssm.getParameter((request) -> request.name(manifest.parameterName(name)).withDecryption(true))
							.parameter().value();
				}
			}

			@Override
			public void writeSecret(String name, String value) {
				try (SsmClient ssm = deployer.client(SsmClient.builder(), deployer.configuration.region)) {
					ssm.putParameter((request) -> request.name(manifest.parameterName(name))
							.type(ParameterType.SECURE_STRING).value(value).overwrite(true));
				}
			}

			@Override
			public Optional<String> getAnswer(String name) {
				return answers.apply(name);
			}

			@Override
			public void progress(String message) {
				deployer.configuration.progress.accept(message);
			}
		};
	}

	/**
	 * Uploads a folder of files to a bucket.
	 */
	private void uploadFiles(String bucket, String component, List<String> exclude) throws IOException {
		Path folder = this.configuration.artifacts.get(component);
		this.configuration.progress.accept("Uploading files of " + component);
		List<Path> files;
		try (Stream<Path> walk = Files.walk(folder)) {
			files = walk.filter(Files::isRegularFile).toList();
		}
		try (S3Client s3 = this.s3()) {
			for (Path file : files) {
				String key = folder.relativize(file).toString().replace('\\', '/');
				if (exclude.stream().anyMatch(key::startsWith)) {
					continue;
				}
				s3.putObject((request) -> request.bucket(bucket).key(key).contentType(contentType(key))
						.cacheControl(cacheControl(key)), RequestBody.fromFile(file));
			}
		}
	}

	/**
	 * Content types of the files a front end has.
	 */
	private static final Map<String, String> CONTENT_TYPES = Map.ofEntries(Map.entry("html", "text/html; charset=utf-8"),
			Map.entry("js", "text/javascript; charset=utf-8"), Map.entry("mjs", "text/javascript; charset=utf-8"),
			Map.entry("css", "text/css; charset=utf-8"), Map.entry("json", "application/json"),
			Map.entry("map", "application/json"), Map.entry("webmanifest", "application/manifest+json"),
			Map.entry("txt", "text/plain; charset=utf-8"), Map.entry("xml", "application/xml"),
			Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"),
			Map.entry("jpeg", "image/jpeg"), Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"),
			Map.entry("avif", "image/avif"), Map.entry("ico", "image/x-icon"), Map.entry("woff", "font/woff"),
			Map.entry("woff2", "font/woff2"), Map.entry("wasm", "application/wasm"), Map.entry("pdf", "application/pdf"));

	static String contentType(String key) {
		int dot = key.lastIndexOf('.');
		String extension = (dot < 0) ? "" : key.substring(dot + 1).toLowerCase(Locale.ROOT);
		return CONTENT_TYPES.getOrDefault(extension, "application/octet-stream");
	}

	/**
	 * Files under <code>assets/</code> are named by their content, so are kept
	 * for a year. Others, such as <code>index.html</code>, are checked each time,
	 * so a new version shows straight away.
	 */
	static String cacheControl(String key) {
		return key.startsWith("assets/") ? "public, max-age=31536000, immutable" : "no-cache";
	}

	/**
	 * Removes each secret under the application's own path it no longer
	 * declares, such as those of a plug in removed. A secret reused by another
	 * component is still declared by it, so is kept. Once no component uses
	 * secrets, all under the path last deployed are removed. Secrets under a
	 * path shared with other applications are never removed here, as they may be
	 * theirs. Values are never read.
	 *
	 * @param keptSecretsPath The application's own path as last deployed, or
	 *                        <code>null</code>.
	 */
	private void removeUnusedSecrets(Manifest manifest, String keptSecretsPath) {
		String path;
		java.util.Set<String> declared = new java.util.HashSet<>();
		if (manifest.secretsPath == null) {
			path = keptSecretsPath; // nothing declared, as no component uses secrets
		} else if (manifest.isOwnSecretsPath()) {
			path = manifest.secretsPath();
			for (Manifest.Secret secret : manifest.secrets) {
				declared.add(manifest.parameterName(secret.name));
			}
		} else {
			path = null;
		}
		if (path == null) {
			return;
		}
		try (SsmClient ssm = this.client(SsmClient.builder(), this.configuration.region)) {
			for (String name : this.secretsKept(ssm, path)) {
				if (!declared.contains(name)) {
					ssm.deleteParameter((request) -> request.name(name));
					this.configuration.progress.accept("Removed secret " + name.substring(path.length()) + ", no longer used");
				}
			}
		}
	}

	/**
	 * Obtains the application's own secrets path, as its main stack was last
	 * given it.
	 *
	 * @return Path, ending with <code>/</code>, or <code>null</code> if none.
	 */
	private String keptSecretsPath() {
		String path = this.existingOutputs(this.configuration.region,
				stackName(this.configuration.application, CloudFormationTemplate.MAIN_STACK))
				.get(CloudFormationTemplate.settingOutput(CloudFormationTemplate.SECRETS_PATH_SETTING));
		return ((path == null) || path.isBlank()) ? null : (path.endsWith("/") ? path : path + "/");
	}

	/**
	 * Lists the names of the secrets kept under the application's own path,
	 * never their values.
	 */
	private List<String> secretsKept(SsmClient ssm, String path) {
		List<String> names = new ArrayList<>();
		ssm.getParametersByPathPaginator((request) -> request.path(path.substring(0, path.length() - 1))
				.recursive(true).withDecryption(false)).forEach(
				(page) -> page.parameters().forEach((parameter) -> names.add(parameter.name())));
		return names;
	}

	/*
	 * ============================ Destroy =================================
	 */

	/**
	 * Removes the application: its stacks, last first, the secrets it declared,
	 * and its uploaded code. Buckets are emptied, and the database's deletion
	 * protection turned off, so nothing is left.
	 *
	 * @throws Exception If fails to remove.
	 */
	public void destroy() throws Exception {
		Manifest manifest = Manifest.read(this.configuration.deployment, this.configuration.application);
		String keptSecretsPath = (manifest.secretsPath == null) ? this.keptSecretsPath() : null;
		List<Manifest.Stack> stacks = new ArrayList<>(manifest.stacks);
		Collections.reverse(stacks);
		EdgeParts edgeParts = this.edgeParts(manifest).orElse(null);
		List<TakeDown.Part> parts = (edgeParts == null) ? List.of() : edgeParts.find(this.configuration.application);
		for (TakeDown.Part part : parts) {
			if (EdgeParts.PLAN.equals(part.kind())) {
				edgeParts.remove(part); // as a distribution on a plan can not be removed
			}
		}
		for (Manifest.Stack stack : stacks) {
			if ((edgeParts == null) || !EdgeParts.isEdge(stack.key)) {
				this.removeStack(this.region(stack), stackName(this.configuration.application, stack.key));
			}
		}
		for (TakeDown.Part part : parts) {
			if (!EdgeParts.PLAN.equals(part.kind())) {
				edgeParts.remove(part);
			}
		}

		// Every secret under the application's own path, else only those it declared
		String ownPath = manifest.isOwnSecretsPath() ? manifest.secretsPath() : keptSecretsPath;
		if (ownPath != null) {
			try (SsmClient ssm = this.client(SsmClient.builder(), this.configuration.region)) {
				for (String name : this.secretsKept(ssm, ownPath)) {
					ssm.deleteParameter((request) -> request.name(name));
					this.configuration.progress.accept("Removed secret " + name.substring(ownPath.length()));
				}
			}
		} else if (!manifest.secrets.isEmpty()) {
			try (SsmClient ssm = this.client(SsmClient.builder(), this.configuration.region)) {
				for (Manifest.Secret secret : manifest.secrets) {
					try {
						ssm.deleteParameter((request) -> request.name(manifest.parameterName(secret.name)));
						this.configuration.progress.accept("Removed secret " + secret.name);
					} catch (ParameterNotFoundException ex) {
						// Already removed
					}
				}
			}
		}

		this.removeStack(this.configuration.region, codeStackName(this.configuration.application));
		this.configuration.progress.accept("Removed " + this.configuration.application);
	}

	private void removeStack(Region region, String name) throws Exception {
		try (CloudFormationClient cloudFormation = this.client(CloudFormationClient.builder(), region)) {
			software.amazon.awssdk.services.cloudformation.model.Stack stack = describe(cloudFormation, name);
			if (stack == null) {
				return;
			}
			if (isChanging(stack.stackStatusAsString())) {
				this.awaitStack(cloudFormation, name, false);
			}

			// What would stop the stack being removed
			List<StackResourceSummary> resources = new ArrayList<>();
			cloudFormation.listStackResourcesPaginator((request) -> request.stackName(name)).stackResourceSummaries()
					.forEach(resources::add);
			for (StackResourceSummary resource : resources) {
				if (resource.physicalResourceId() == null) {
					continue;
				}
				switch (resource.resourceType()) {
				case "AWS::S3::Bucket":
					this.emptyBucket(region, resource.physicalResourceId());
					break;
				case "AWS::DSQL::Cluster":
					try (DsqlClient dsql = this.client(DsqlClient.builder(), region)) {
						this.configuration.progress.accept("Turning off deletion protection of the database");
						dsql.updateCluster((request) -> request.identifier(resource.physicalResourceId())
								.deletionProtectionEnabled(false));
					}
					break;
				default:
					break;
				}
			}

			this.configuration.progress.accept("Removing " + name);
			cloudFormation.deleteStack((request) -> request.stackName(name));
			this.awaitDeleted(cloudFormation, name);
		}
	}

	private void emptyBucket(Region region, String bucket) {
		try (S3Client s3 = this.client(S3Client.builder().forcePathStyle(this.isEmulator()), region)) {
			this.configuration.progress.accept("Emptying bucket " + bucket);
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

}
