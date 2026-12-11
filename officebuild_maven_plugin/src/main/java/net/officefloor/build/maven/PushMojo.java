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
import net.officefloor.build.deployer.Operations;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Pushes a branch to the application's CodeCommit repository, in its
 * operations stack, which removing the application never touches. Pushing
 * <code>main</code> starts the release pipeline, which deploys it. The push is
 * signed from Java, so no AWS command line is needed.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_PUSH</code> followed by
 * its JSON: <code>pushed</code> with the <code>repository</code>'s stack, or a
 * failure, <code>not_connected</code> when there is no AWS sign in,
 * <code>not_set_up</code> when there is no operations stack,
 * <code>rejected</code> when the repository has changes the branch has not, or
 * <code>failed</code>, with its <code>message</code>.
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
			result = deployer.push(Path.of(this.baseDirectory.getPath()), this.branch);
		} catch (Exception ex) {
			this.fail("failed", "Failed to push " + this.branch + ": " + ex.getMessage());
			return;
		}
		switch (result.status()) {
		case PUSHED -> {
			Map<String, Object> answer = new LinkedHashMap<>();
			answer.put("status", "pushed");
			answer.put("repository", Operations.stackName(this.application));
			getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		}
		case REJECTED -> this.fail("rejected", "The repository has changes " + this.branch
				+ " has not, so it was not pushed: " + result.output().strip());
		case NOT_SET_UP -> this.fail("not_set_up",
				this.application + " has no operations stack, so no repository. Set it up first");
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
