package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.TakeDown;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Removes the application from its AWS account for good, so it can be
 * released again from a clean start: its stacks, its release pipeline, and the
 * buckets, tables, log groups and roles named after it, with the secrets a
 * deployment from this computer declared. The code's CodeCommit repository
 * only given <code>officebuild.deleteRepository</code>.
 * <p>
 * Only a person runs it. It is never offered to the AI. Nothing is removed
 * unless <code>officebuild.confirm</code> is the application's name. Without
 * it, what would be removed is listed, with a warning.
 * <p>
 * It is best effort: it finds what OfficeBuild makes by the names it gives
 * them now, so what was changed or added by hand, or named another way by an
 * older version, may be left. The person checks AWS themselves after.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_DESTROY</code> followed
 * by its JSON, with <code>status</code>: <code>removed</code>,
 * <code>confirm_needed</code>, <code>nothing_found</code>, or a failure,
 * <code>not_connected</code> when there is no AWS sign in,
 * <code>stack_not_removed</code> when a stack could not be removed, so those
 * after it were left, <code>partly_removed</code> when the stacks were removed
 * but some of what they left was not, or <code>failed</code>, with its
 * <code>message</code>. Each part found is in <code>found</code>, and each not
 * removed in <code>left</code>, with AWS's own <code>reason</code>, for the
 * person's AI to explain.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "destroy", threadSafe = true, requiresProject = false)
public class DestroyMojo extends AbstractMojo {

	/**
	 * Start of the answer's line.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_DESTROY ";

	/**
	 * The warning, given before anything is removed and once done.
	 */
	public static final List<String> WARNING = List.of(
			"WARNING: this removes the application from AWS for good. Its web site, its data, its files, its users,",
			"its release pipeline and everything else listed are deleted, and can not be got back.",
			"It is best effort. It finds only what OfficeAssistant made, by the names it gives them now. Anything",
			"changed or added by hand in AWS, or named another way by an older version, may be left, and may keep",
			"costing money. Secrets kept in Parameter Store are left, unless deployed from this computer.",
			"Check in the AWS console yourself that everything is gone. You are responsible for your AWS account.");

	/**
	 * Environment removed, for the secrets a deployment from this computer
	 * declared.
	 */
	@Parameter(property = "officebuild.environment", defaultValue = "production")
	String environment;

	/**
	 * Directory the deployment was written to, if deployed from this computer.
	 * Defaults to <code>target/officebuild/&lt;environment&gt;</code>.
	 */
	@Parameter(property = "officebuild.outputDirectory")
	File outputDirectory;

	/**
	 * Name of the application, naming its stacks.
	 */
	@Parameter(property = "officebuild.application", required = true)
	String application;

	/**
	 * Region of the application.
	 */
	@Parameter(property = "officebuild.region", required = true)
	String region;

	/**
	 * The application's name again, typed by the person, to remove it. Without
	 * it, only what would be removed is listed.
	 */
	@Parameter(property = "officebuild.confirm")
	String confirm;

	/**
	 * Whether the code's CodeCommit repository is deleted too, leaving only the
	 * code on this computer.
	 */
	@Parameter(property = "officebuild.deleteRepository", defaultValue = "false")
	boolean deleteRepository;

	/**
	 * Profile to sign in to AWS with. AWS's usual credentials when not given.
	 */
	@Parameter(property = "officebuild.profile")
	String profile;

	/**
	 * Port of AWS Emulator to use in place of AWS, started if not running. AWS
	 * when not given.
	 */
	@Parameter(property = "officebuild.emulatorPort")
	Integer emulatorPort;

	/**
	 * Directory of the project.
	 */
	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	/**
	 * Reaches AWS. Given in tests, otherwise from {@link #profile}.
	 */
	AwsAccess access;

	/**
	 * Gives the take down shorter waits in tests.
	 */
	UnaryOperator<TakeDown> waits = UnaryOperator.identity();

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Assembly.checkEnvironment(this.environment);
		Path base = (this.baseDirectory != null) ? this.baseDirectory.toPath() : Path.of("").toAbsolutePath();
		Path deployment = (this.outputDirectory != null) ? this.outputDirectory.toPath()
				: Assembly.defaultDirectory(base, this.environment);
		AwsAccess access = (this.access != null) ? this.access
				: Access.of(this.emulatorPort, this.profile, getLog()::info);

		// Signed in, before anything is looked for
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			this.fail("not_connected", "Not signed in to AWS. Connect to AWS, then remove again", null);
		}

		// Find, and remove if confirmed
		TakeDown.Result result;
		try {
			TakeDown takeDown = new TakeDown(this.application, Region.of(this.region), access, getLog()::info)
					.deployment(deployment).deleteRepository(this.deleteRepository);
			result = this.waits.apply(takeDown).run(this.confirm);
		} catch (Exception ex) {
			this.fail("failed", "Failed to remove " + this.application + ": " + ex.getMessage(), null);
			return;
		}

		// Answer
		switch (result.status()) {
		case NOTHING_FOUND -> {
			getLog().info("Nothing in AWS is named after " + this.application + " in " + this.region
					+ ". Check the application's name and Region.");
			this.answer(result);
		}
		case CONFIRM_NEEDED -> {
			this.warn();
			getLog().warn("This removes from AWS:");
			for (TakeDown.Part part : result.found()) {
				getLog().warn("  " + describe(part));
			}
			if (!this.deleteRepository) {
				getLog().warn("The code's repository in CodeCommit is kept. Give -Dofficebuild.deleteRepository=true"
						+ " to delete it too, leaving only the code on this computer.");
			}
			getLog().warn("Nothing has been removed. To remove all of the above, run again with -Dofficebuild.confirm="
					+ this.application);
			this.answer(result);
		}
		case REMOVED -> {
			getLog().info("Removed " + this.application + ".");
			this.warn();
			this.answer(result);
		}
		case STACK_NOT_REMOVED -> {
			TakeDown.Part stack = result.left().get(0);
			this.fail("stack_not_removed", "Could not remove " + stack.name() + " in " + stack.region()
					+ ", so what is after it is still there: " + stack.reason(), result);
		}
		case PARTLY_REMOVED -> this.fail("partly_removed", "Removed the stacks of " + this.application
				+ ", but not all they left. Check what is left in the AWS console", result);
		}
	}

	private void warn() {
		for (String line : WARNING) {
			getLog().warn(line);
		}
	}

	private static String describe(TakeDown.Part part) {
		return part.kind().replace('_', ' ') + " " + part.name()
				+ ((part.region() != null) ? " in " + part.region() : "");
	}

	private static List<Map<String, Object>> parts(List<TakeDown.Part> parts) {
		List<Map<String, Object>> list = new ArrayList<>();
		for (TakeDown.Part part : parts) {
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("kind", part.kind());
			entry.put("name", part.name());
			if (part.region() != null) {
				entry.put("region", part.region());
			}
			if (part.reason() != null) {
				entry.put("reason", part.reason());
			}
			list.add(entry);
		}
		return list;
	}

	/**
	 * Writes the answer's line.
	 */
	private void answer(TakeDown.Result result) {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", result.status().getValue());
		answer.put("found", parts(result.found()));
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
	}

	/**
	 * Writes the failure's line, then fails.
	 */
	private void fail(String status, String message, TakeDown.Result result) throws MojoFailureException {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", status);
		answer.put("message", message);
		if (result != null) {
			answer.put("found", parts(result.found()));
			answer.put("left", parts(result.left()));
		}
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		throw new MojoFailureException(message);
	}

}
