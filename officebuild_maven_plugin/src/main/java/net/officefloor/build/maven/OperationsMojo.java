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
 * Reads the stack that runs the application, <code>&lt;application&gt;-operations</code>,
 * and how its release pipeline's latest run went. Given
 * <code>officebuild.setUp</code>, makes it, or upgrades an older one, which
 * needs the full rights of the person's sign in.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_OPERATIONS</code>
 * followed by its JSON: the <code>status</code>, <code>none</code>,
 * <code>current</code>, <code>older</code> or <code>newer</code>, and the
 * pipeline's latest <code>run</code>, <code>none</code>, <code>running</code>,
 * <code>succeeded</code>, <code>image_not_found</code>,
 * <code>deploy_failed</code> or <code>failed</code>. Setting up adds
 * <code>set_up</code>, <code>made</code>, <code>upgraded</code> or
 * <code>unchanged</code>. A failure is <code>not_connected</code> when there is
 * no AWS sign in, <code>newer</code> when a newer OfficeBuild made it, or
 * <code>failed</code>, with its <code>message</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "operations", threadSafe = true)
public class OperationsMojo extends AbstractMojo {

	/**
	 * Start of the answer's line.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_OPERATIONS ";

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
	 * Whether to make the operations stack, or upgrade an older one.
	 */
	@Parameter(property = "officebuild.setUp", defaultValue = "false")
	boolean setUp;

	/**
	 * Version of OfficeBuild the application names, whose build image the
	 * deploy starts on. This plugin's own version when not given.
	 */
	@Parameter(property = "officebuild.version", defaultValue = "${plugin.version}")
	String officebuildVersion;

	/**
	 * Repository of the build images, such as one in the account's own ECR for
	 * a trial. OfficeFloor's in Amazon ECR Public when not given.
	 */
	@Parameter(property = "officebuild.imageRepository")
	String imageRepository;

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
		Deployer deployer;
		try {
			deployer = new Deployer(new Deployer.Configuration(this.baseDirectory.toPath(), this.application,
					Region.of(this.region), access).progress(getLog()::info));
		} catch (IllegalArgumentException ex) {
			this.fail("failed", ex.getMessage());
			return;
		}

		// Signed in, before anything is read
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			this.fail("not_connected", "Not signed in to AWS. Connect to AWS, then try again");
		}

		Map<String, Object> answer = new LinkedHashMap<>();
		try {
			Operations.Status status = deployer.operationsStatus();
			if (this.setUp) {
				if (status == Operations.Status.newer) {
					this.fail("newer", Operations.stackName(this.application)
							+ " was made by a newer OfficeBuild, so is left as it is");
				}
				deployer.ensureOperations(this.officebuildVersion, this.imageRepository);
				answer.put("set_up", switch (status) {
				case none -> "made";
				case older -> "upgraded";
				default -> "unchanged";
				});
				status = deployer.operationsStatus();
			}
			answer.put("status", status.name());
			answer.put("run", deployer.latestRun().name());
		} catch (MojoFailureException ex) {
			throw ex;
		} catch (Exception ex) {
			this.fail("failed", "Failed with the operations of " + this.application + ": " + ex.getMessage());
			return;
		}
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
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
