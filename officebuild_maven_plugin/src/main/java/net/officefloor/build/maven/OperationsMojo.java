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
 * needs the full rights of the person's sign in. Setting up first makes the
 * code's CodeCommit repository when it is not there, which no stack holds,
 * adding <code>repository</code> <code>made</code>, so a repository deleted is
 * made again, for the code on this computer to be pushed to.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_OPERATIONS</code>
 * followed by its JSON: the <code>status</code>, <code>none</code>,
 * <code>current</code>, <code>older</code> or <code>newer</code>, and the
 * pipeline's latest <code>run</code>, <code>none</code>, <code>running</code>,
 * <code>succeeded</code>, <code>image_not_found</code>,
 * <code>deploy_failed</code> or <code>failed</code>. Setting up adds
 * <code>set_up</code>, <code>made</code>, <code>upgraded</code> or
 * <code>unchanged</code>. Once made, <code>version</code> is the stack's own
 * version, <code>application</code> and <code>region</code> where its code
 * and pipeline are, and <code>narrow_role</code> names the role the person's
 * sign in takes day to day.
 * <p>
 * Given <code>officebuild.commit</code>, the run is the latest of that commit,
 * <code>none</code> until the pipeline starts it, with the <code>action</code>
 * running, <code>CheckVersion</code> or <code>Deploy</code>. While deploying,
 * <code>parts_made</code> and <code>parts_of</code> are how many of the
 * application's parts AWS has made, once its log tells. Given
 * <code>officebuild.startRun</code>, a run is started first, deploying the
 * commit given, or the <code>release</code> branch as it now is, adding
 * <code>started</code>. Nothing else starts a run: pushing starts nothing.
 * <code>officebuild.pipelineEndpoint</code> names a stand in for CodePipeline,
 * as AWS Emulator can not run the pipeline's builds.
 * <p>
 * A failure is <code>not_connected</code> when there is no AWS sign in,
 * <code>newer</code> when a newer OfficeBuild made it, <code>not_set_up</code>
 * when starting a run with no operations stack, or <code>failed</code>, with its
 * <code>message</code>.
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
	 * Commit whose run is answered, rather than the latest run.
	 */
	@Parameter(property = "officebuild.commit")
	String commit;

	/**
	 * Whether to start a run, deploying {@link #commit}, or the
	 * <code>release</code> branch as it now is.
	 */
	@Parameter(property = "officebuild.startRun", defaultValue = "false")
	boolean startRun;

	/**
	 * Address of a stand in for CodePipeline, where AWS Emulator can not run
	 * the pipeline.
	 */
	@Parameter(property = "officebuild.pipelineEndpoint")
	String pipelineEndpoint;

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
					Region.of(this.region), access).progress(getLog()::info)
					.pipelineEndpoint(((this.pipelineEndpoint == null) || this.pipelineEndpoint.isBlank()) ? null
							: java.net.URI.create(this.pipelineEndpoint.strip())));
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
				if (deployer.ensureRepository()) {
					answer.put("repository", "made");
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
			if (status != Operations.Status.none) {
				Map<String, String> outputs = deployer.operationsOutputs();
				answer.put("version", Integer.parseInt(outputs.getOrDefault(Operations.VERSION_OUTPUT, "0").strip()));
				answer.put("application", this.application);
				answer.put("region", this.region);
				String narrowRole = outputs.get(Operations.NARROW_ROLE_OUTPUT);
				if (narrowRole != null) {
					answer.put("narrow_role", narrowRole);
				}
			}
			if (this.startRun) {
				if (status == Operations.Status.none) {
					this.fail("not_set_up", Operations.stackName(this.application)
							+ " is not made, so there is no pipeline to run. Set it up first");
				}
				deployer.startRun(((this.commit == null) || this.commit.isBlank()) ? null : this.commit.strip());
				answer.put("started", true);
			}
			Operations.Progress progress = deployer.run(this.commit);
			answer.put("run", progress.run().name());
			if (progress.action() != null) {
				answer.put("action", progress.action());
			}
			if (progress.parts() != null) {
				answer.put("parts_made", progress.parts().done());
				answer.put("parts_of", progress.parts().of());
			}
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
