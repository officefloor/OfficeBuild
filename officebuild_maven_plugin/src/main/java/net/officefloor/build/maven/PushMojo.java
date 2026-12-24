package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.CodePush;
import net.officefloor.build.deployer.Deployer;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Pushes a branch to the application's CodeCommit repository, which no stack
 * holds, so removing the application never touches it. A push starts nothing:
 * the release pipeline deploys the <code>release</code> branch only when a run
 * is started, with <code>officebuild:operations</code>. Given
 * <code>officebuild.delete</code>, the branch is deleted from the repository in
 * place of pushed, such as the release branch once released. Given
 * <code>officebuild.force</code>, the branch replaces the repository's, as for
 * a prototype's branch, which going back rewrites. Given
 * <code>officebuild.lease</code>, a commit, or <code>none</code> for a branch
 * that must not be there, the push or delete is made only if the repository's
 * branch is still as that, else is <code>rejected</code>, as for the release
 * branch, the lock. The push is
 * signed from Java, so no AWS command line is needed.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_PUSH</code> followed by
 * its JSON: <code>pushed</code>, or <code>deleted</code>, also when it was not
 * there, or a failure, <code>not_connected</code> when there is no AWS sign in,
 * <code>gone</code> when CodeCommit has no repository of the application's
 * name, never answered when CodeCommit refuses, <code>rejected</code> when the
 * repository has changes the branch has not, or <code>failed</code>, with its
 * <code>message</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "push", threadSafe = true)
public class PushMojo extends AbstractMojo {

	/**
	 * Start of the answer's line.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_PUSH ";

	/**
	 * Name of the application, naming its repository.
	 */
	@Parameter(property = "officebuild.application", required = true)
	String application;

	/**
	 * AWS Region of the repository, as the application's.
	 */
	@Parameter(property = "officebuild.region", required = true)
	String region;

	/**
	 * AWS profile signed in with, or AWS's usual credentials when not given.
	 */
	@Parameter(property = "officebuild.profile")
	String profile;

	/**
	 * Port of AWS Emulator to use in place of AWS, started if not running, such
	 * as to try going live end to end. AWS when not given.
	 */
	@Parameter(property = "officebuild.emulatorPort")
	Integer emulatorPort;

	/**
	 * Branch pushed.
	 */
	@Parameter(property = "officebuild.branch", defaultValue = "main")
	String branch;

	/**
	 * Whether the branch is deleted from the repository, in place of pushed.
	 */
	@Parameter(property = "officebuild.delete", defaultValue = "false")
	boolean delete;

	/**
	 * Whether the branch replaces the repository's, even losing what it has of
	 * it that this has not, as for a prototype's branch, which going back
	 * rewrites.
	 */
	@Parameter(property = "officebuild.force", defaultValue = "false")
	boolean force;

	/**
	 * Commit the repository's branch must be at for the push or delete to be
	 * made, or {@link #LEASE_NONE} for a branch that must not be there. Not
	 * given, a push only adds to the branch, unless {@link #force}d.
	 */
	@Parameter(property = "officebuild.lease")
	String lease;

	/**
	 * {@link #lease} for a branch that must not be there.
	 */
	public static final String LEASE_NONE = "none";

	/**
	 * Directory of the project, within its Git repository.
	 */
	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	/**
	 * Reaches AWS. Given in tests, otherwise from {@link #profile}.
	 */
	AwsAccess access;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Deployer deployer;
		AwsAccess access = (this.access != null) ? this.access : Access.of(this.emulatorPort, this.profile, getLog()::info);
		try {
			deployer = new Deployer(new Deployer.Configuration(this.baseDirectory.toPath(), this.application,
					Region.of(this.region), access).progress(getLog()::info));
		} catch (IllegalArgumentException ex) {
			this.fail("failed", ex.getMessage());
			return;
		}

		// Signed in, before anything is made
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			this.fail("not_connected", "Not signed in to AWS. Connect to AWS, then push again");
		}

		// Push
		CodePush.Result result;
		try {
			Path folder = Path.of(this.baseDirectory.getPath());
			if (this.lease != null) {
				String expected = LEASE_NONE.equals(this.lease) ? CodePush.NOT_THERE : this.lease;
				result = this.delete ? deployer.deleteBranchLeased(folder, this.branch, expected)
						: deployer.pushLeased(folder, this.branch, expected);
			} else {
				result = this.delete ? deployer.deleteBranch(folder, this.branch)
						: deployer.push(folder, this.branch, this.force);
			}
		} catch (Exception ex) {
			this.fail("failed", "Failed to push " + this.branch + ": " + ex.getMessage());
			return;
		}
		switch (result.status()) {
		case PUSHED, DELETED -> {
			Map<String, Object> answer = new LinkedHashMap<>();
			answer.put("status", (result.status() == CodePush.Status.PUSHED) ? "pushed" : "deleted");
			getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		}
		case REJECTED -> this.fail("rejected", ((this.lease != null)
				? "The repository's " + this.branch + " is not as expected, so it was not "
						+ (this.delete ? "deleted" : "pushed")
				: "The repository has changes " + this.branch + " has not, so it was not pushed") + ": "
				+ result.output().strip());
		case GONE -> this.fail("gone",
				"There is no repository named " + this.application + " in CodeCommit. Set it up to make it");
		default -> this.fail("failed", "Failed to push " + this.branch + ": " + result.output().strip());
		}
	}

	/**
	 * Writes the failure's line, then fails.
	 */
	private void fail(String status, String message) throws MojoFailureException {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", status);
		answer.put("message", message);
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		throw new MojoFailureException(message);
	}

}
