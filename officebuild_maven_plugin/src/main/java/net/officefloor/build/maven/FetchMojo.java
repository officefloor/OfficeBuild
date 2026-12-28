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

import tools.jackson.databind.ObjectMapper;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.CodePush;
import net.officefloor.build.deployer.Deployer;
import software.amazon.awssdk.regions.Region;

/**
 * <p>
 * Fetches a branch, <code>main</code> by default, from the application's
 * CodeCommit repository, where the code is kept, into
 * <code>refs/remotes/codecommit/</code> and its name. The folder's own branches
 * are left as they are, so whoever asked decides how to take it in, such as
 * an upgrade that reached <code>main</code> while a change was under way.
 * <p>
 * Answers one line, <code>OFFICEBUILD_FETCH</code> then JSON, with a fixed
 * status: <code>fetched</code>, or <code>not_found</code> when the repository
 * has no such branch. Failing, the status is <code>gone</code> when CodeCommit
 * has no repository of the application's name, never answered when CodeCommit
 * refuses, <code>not_connected</code>, or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "fetch", threadSafe = true)
public class FetchMojo extends AbstractMojo {

	/**
	 * Start of the line answering how it went.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_FETCH ";

	@Parameter(property = "officebuild.application", required = true)
	String application;

	@Parameter(property = "officebuild.region", required = true)
	String region;

	@Parameter(property = "officebuild.profile")
	String profile;

	@Parameter(property = "officebuild.emulatorPort")
	Integer emulatorPort;

	@Parameter(property = "officebuild.branch", defaultValue = "main")
	String branch;

	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	/**
	 * {@link AwsAccess}, given by tests.
	 */
	AwsAccess access;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		AwsAccess access = (this.access != null) ? this.access
				: Access.of(this.emulatorPort, this.profile, getLog()::info);
		Deployer deployer;
		try {
			deployer = new Deployer(new Deployer.Configuration(this.baseDirectory.toPath(), this.application,
					Region.of(this.region), access).progress(getLog()::info));
		} catch (IllegalArgumentException ex) {
			this.fail("failed", ex.getMessage());
			return;
		}

		// Signed in, before anything is fetched
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			this.fail("not_connected", "Not signed in to AWS. Connect to AWS, then fetch again");
		}

		CodePush.Result result;
		try {
			result = deployer.fetch(Path.of(this.baseDirectory.getPath()), this.branch);
		} catch (Exception ex) {
			this.fail("failed", "Failed to fetch " + this.branch + ": " + ex.getMessage());
			return;
		}
		switch (result.status()) {
		case FETCHED, NOT_FOUND -> {
			Map<String, Object> answer = new LinkedHashMap<>();
			answer.put("status", (result.status() == CodePush.Status.FETCHED) ? "fetched" : "not_found");
			answer.put("ref", CodePush.FETCHED_PREFIX + this.branch);
			getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		}
		case GONE -> this.fail("gone",
				"There is no repository named " + this.application + " in CodeCommit. Set it up to make it");
		default -> this.fail("failed", "Failed to fetch " + this.branch + ": " + result.output().strip());
		}
	}

	/**
	 * Fails, answering with the status.
	 */
	private void fail(String status, String message) throws MojoFailureException {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", status);
		answer.put("message", message);
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		throw new MojoFailureException(message);
	}

}
