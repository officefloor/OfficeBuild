package net.officefloor.build.maven;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Deployer;
import net.officefloor.build.deployer.Operations;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Makes the read only role, <code>officebuild-investigate</code>, or brings it
 * up to date, so the AI can look at the account in the AWS console while
 * looking into a problem with the person. It reads everything AWS's read only
 * policy allows, but the application's data, its people and secrets. It is one
 * in each account, taken from the person's sign in for an hour at most. Needs
 * the full rights of the person's sign in.
 * <p>
 * Answers one line, <code>OFFICEBUILD_INVESTIGATE</code> then JSON, with a
 * fixed status: <code>ready</code>, with the <code>role</code>'s ARN. Failing,
 * the status is <code>not_connected</code> or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "investigate", threadSafe = true)
public class InvestigateMojo extends AbstractMojo {

	/**
	 * Start of the line answering.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_INVESTIGATE ";

	/**
	 * Name of the application.
	 */
	@Parameter(property = "officebuild.application", required = true)
	String application;

	/**
	 * AWS Region of the application.
	 */
	@Parameter(property = "officebuild.region", required = true)
	String region;

	/**
	 * AWS profile signed in with, or AWS's usual credentials when not given.
	 */
	@Parameter(property = "officebuild.profile")
	String profile;

	/**
	 * Port of AWS Emulator to use in place of AWS. AWS when not given.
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

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		AwsAccess access = (this.access != null) ? this.access
				: Access.of(this.emulatorPort, this.profile, getLog()::info);

		// Signed in, before anything is made
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			this.fail("not_connected", "Not signed in to AWS. Connect to AWS, then try again");
		}

		String role;
		try {
			role = new Deployer(new Deployer.Configuration(this.baseDirectory.toPath(), this.application,
					Region.of(this.region), access).progress(getLog()::info)).ensureInvestigateRole();
		} catch (Exception ex) {
			this.fail("failed", "Failed to make " + Operations.INVESTIGATE_ROLE + ": " + ex.getMessage());
			return;
		}
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", "ready");
		answer.put("role", role);
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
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
