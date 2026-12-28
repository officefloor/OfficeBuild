package net.officefloor.build.deployer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/**
 * The stack that runs an application, <code>&lt;application&gt;-operations</code>:
 * its code's repository, the release pipeline, the boundary of the roles the
 * application's stacks make, and the roles that deploy it. See The operations
 * stack in OfficeBuild's <code>docs/design.md</code>.
 *
 * @author Daniel Sagenschneider
 */
public class Operations {

	/**
	 * Version of the operations stack, raised as it changes, so an older one is
	 * upgraded. Matches the <code>Version</code> output of its template.
	 */
	public static final int VERSION = 2;

	/**
	 * Repository of the build images, tagged with the platform's version.
	 */
	public static final String IMAGE_REPOSITORY = "public.ecr.aws/officefloor/officebuild";

	/**
	 * Name of the repository in the account's own ECR holding the build image
	 * of a version not yet published, pushed there by
	 * <code>build-image/push.sh</code>.
	 */
	public static final String ACCOUNT_IMAGE_REPOSITORY = "officebuild";

	/**
	 * Obtains the repository of the build images. ECR Public holds only the
	 * published versions, so a SNAPSHOT is taken from the account's own ECR.
	 *
	 * @param given              Repository given, or <code>null</code>.
	 * @param officebuildVersion Version of OfficeBuild the application names.
	 * @param account            Obtains the account's ID.
	 * @param region             Region of the account's ECR.
	 * @return Repository of the build images.
	 */
	public static String imageRepository(String given, String officebuildVersion, Supplier<String> account,
			String region) {
		if ((given != null) && !given.isBlank()) {
			return given;
		} else if ((officebuildVersion != null) && officebuildVersion.endsWith("-SNAPSHOT")) {
			return account.get() + ".dkr.ecr." + region + ".amazonaws.com/" + ACCOUNT_IMAGE_REPOSITORY;
		}
		return IMAGE_REPOSITORY;
	}

	/**
	 * Name of the read only role, one in each account, with which the AI looks
	 * at the account in the AWS console while investigating with the person.
	 */
	public static final String INVESTIGATE_ROLE = "officebuild-investigate";

	/**
	 * Policy the read only role starts from: AWS's own, reading everything.
	 */
	static final String READ_ONLY_POLICY = "arn:aws:iam::aws:policy/ReadOnlyAccess";

	/**
	 * What the read only role is denied, though AWS's read only policy allows it:
	 * reading the application's data, its people, and secrets.
	 */
	static final java.util.List<String> INVESTIGATE_DENIED = java.util.List.of("s3:GetObject",
			"s3:GetObjectVersion", "dynamodb:GetItem", "dynamodb:BatchGetItem", "dynamodb:Query", "dynamodb:Scan",
			"dynamodb:GetRecords", "dynamodb:ExecuteStatement", "dynamodb:BatchExecuteStatement",
			"dynamodb:PartiQLSelect", "dsql:DbConnect", "dsql:DbConnectAdmin", "ssm:GetParameter",
			"ssm:GetParameters", "ssm:GetParametersByPath", "ssm:GetParameterHistory",
			"secretsmanager:GetSecretValue", "secretsmanager:BatchGetSecretValue", "kms:Decrypt",
			"cognito-idp:ListUsers", "cognito-idp:ListUsersInGroup", "cognito-idp:AdminGetUser");

	public static final String VERSION_OUTPUT = "Version";

	/**
	 * Branch the pipeline deploys: the one release under way. A push to it
	 * starts nothing, so each stage's commit is kept without being deployed, and
	 * a run is started naming its commit.
	 */
	public static final String RELEASE_BRANCH = "release";

	/**
	 * Name of the pipeline's source action, whose commit a run is started with.
	 */
	static final String SOURCE_ACTION = "Source";

	static final String PIPELINE_OUTPUT = "Pipeline";

	static final String DEPLOY_ROLE_OUTPUT = "DeployRole";

	static final String BOUNDARY_OUTPUT = "Boundary";

	public static final String NARROW_ROLE_OUTPUT = "NarrowRole";

	/**
	 * Prefix of the line Check version writes with its status.
	 */
	static final String PIPELINE_ANSWER = "OFFICEBUILD_PIPELINE ";

	/**
	 * How the operations stack stands against this OfficeBuild.
	 */
	public static enum Status {

		/**
		 * There is no operations stack, so it is to be made.
		 */
		none,

		/**
		 * It is this version.
		 */
		current,

		/**
		 * It is older, so it is to be upgraded.
		 */
		older,

		/**
		 * It was made by a newer OfficeBuild, so it is never changed.
		 */
		newer;

		/**
		 * Obtains the status from the stack's version.
		 *
		 * @param version Version output, or <code>null</code> if no stack.
		 * @return {@link Status}.
		 */
		static Status of(String version) {
			if (version == null) {
				return none;
			}
			int running;
			try {
				running = Integer.parseInt(version.trim());
			} catch (NumberFormatException ex) {
				return newer; // not understood, so never changed
			}
			return (running == VERSION) ? current : (running < VERSION) ? older : newer;
		}
	}

	/**
	 * How the pipeline's latest run went.
	 */
	public static enum Run {

		/**
		 * No run yet.
		 */
		none,

		/**
		 * Still running.
		 */
		running,

		/**
		 * Deployed.
		 */
		succeeded,

		/**
		 * No build image for the application's <code>officebuild-version</code>,
		 * so nothing was deployed.
		 */
		image_not_found,

		/**
		 * The deploy failed, so CloudFormation left the application as it was.
		 */
		deploy_failed,

		/**
		 * Failed otherwise, or was stopped.
		 */
		failed
	}

	/**
	 * Name of the pipeline's action checking the build image's version.
	 */
	public static final String CHECK_VERSION_ACTION = "CheckVersion";

	/**
	 * Name of the pipeline's action deploying.
	 */
	public static final String DEPLOY_ACTION = "Deploy";

	/**
	 * How a run is going.
	 *
	 * @param run    {@link Run}.
	 * @param action Action running, such as {@link #DEPLOY_ACTION}, or
	 *               <code>null</code> when not running or not known.
	 * @param parts  {@link Parts} while {@link #DEPLOY_ACTION} runs, or
	 *               <code>null</code> when not deploying or none is told yet.
	 */
	public static record Progress(Run run, String action, Parts parts) {
	}

	/**
	 * How many of the application's parts AWS has made in a deploy.
	 *
	 * @param done Parts made.
	 * @param of   Parts to make, of the stacks begun so far.
	 */
	public static record Parts(int done, int of) {
	}

	/**
	 * How {@link Deployer} tells how many of a stack's parts are made.
	 */
	private static final java.util.regex.Pattern PARTS_MADE = java.util.regex.Pattern
			.compile("Made (\\d+) of (\\d+) parts of (\\S+)");

	/**
	 * Obtains how many parts a deploy has made, from its log. The stacks are
	 * made one after another, so all those begun are counted together.
	 *
	 * @param log Lines of the deploy's log.
	 * @return {@link Parts}, or <code>null</code> if none is told.
	 */
	static Parts partsMade(java.util.List<String> log) {
		java.util.Map<String, Parts> stacks = new java.util.HashMap<>();
		for (String line : log) {
			java.util.regex.Matcher told = PARTS_MADE.matcher(line);
			if (told.find()) {
				stacks.put(told.group(3), new Parts(Integer.parseInt(told.group(1)), Integer.parseInt(told.group(2))));
			}
		}
		return stacks.isEmpty() ? null
				: new Parts(stacks.values().stream().mapToInt(Parts::done).sum(),
						stacks.values().stream().mapToInt(Parts::of).sum());
	}

	/**
	 * Obtains the name of the operations stack.
	 *
	 * @param application Name of the application.
	 * @return Name of the stack.
	 */
	public static String stackName(String application) {
		return application + "-operations";
	}

	/**
	 * Obtains the template of the operations stack.
	 *
	 * @return Template.
	 */
	static String template() {
		try (InputStream template = Operations.class.getResourceAsStream("operations.yaml")) {
			if (template == null) {
				throw new IllegalStateException("No operations.yaml beside " + Operations.class.getName());
			}
			return new String(template.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException ex) {
			throw new IllegalStateException("Failed to read operations.yaml", ex);
		}
	}

	/**
	 * Reads the status Check version wrote in its log.
	 *
	 * @param line Line of the log.
	 * @return Status, or <code>null</code> if the line gives none.
	 */
	static String checkVersionStatus(String line) {
		int start = (line == null) ? -1 : line.indexOf(PIPELINE_ANSWER);
		if (start < 0) {
			return null;
		}
		java.util.regex.Matcher status = java.util.regex.Pattern.compile("\"status\"\\s*:\\s*\"([a-z_]+)\"")
				.matcher(line.substring(start + PIPELINE_ANSWER.length()));
		return status.find() ? status.group(1) : null;
	}

	/**
	 * All access is through {@link Deployer}.
	 */
	private Operations() {
	}

}
