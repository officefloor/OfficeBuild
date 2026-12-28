package net.officefloor.build.maven;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import tools.jackson.databind.ObjectMapper;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Deployer;
import software.amazon.awssdk.regions.Region;

/**
 * <p>
 * Reads what is deployed of the application, as the release pipeline deployed
 * it, from what was built here: its address, what the work after deployment
 * would still ask, and whether an administrator is needed, as the application
 * has a way of signing in, any way, and no administrator yet. Nothing is
 * changed.
 * <p>
 * Finding what would be asked may need more than reading the stacks, such as
 * reading the users, so <code>-Dofficebuild.asks=false</code> reads only the
 * address.
 * <p>
 * Answers one line, <code>OFFICEBUILD_DEPLOYED</code> then JSON, with a fixed
 * status: <code>deployed</code>, with <code>address</code>,
 * <code>unanswered</code> and <code>administratorNeeded</code>, or
 * <code>not_deployed</code>. Failing, the status is
 * <code>not_connected</code> or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "deployed", threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class DeployedMojo extends AbstractMojo {

	/**
	 * Start of the line answering what is deployed.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_DEPLOYED ";

	/**
	 * Address the application is served at on AWS Emulator, by a stand in, as
	 * AWS Emulator has no hosting. Never given for AWS.
	 */
	@Parameter(property = "officebuild.emulatorAddress")
	String emulatorAddress;

	@Parameter(property = "officebuild.components", required = true)
	List<File> components;

	@Parameter(property = "officebuild.environment", defaultValue = "production")
	String environment;

	@Parameter(property = "officebuild.outputDirectory")
	File outputDirectory;

	@Parameter(property = "officebuild.application", required = true)
	String application;

	@Parameter(property = "officebuild.region", required = true)
	String region;

	@Parameter(property = "officebuild.profile")
	String profile;

	@Parameter(property = "officebuild.emulatorPort")
	Integer emulatorPort;

	@Parameter(property = "officebuild.asks", defaultValue = "true")
	boolean asks;

	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

	/**
	 * {@link AwsAccess}, given by tests.
	 */
	AwsAccess access;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Assembly.checkEnvironment(this.environment);
		Path base = this.baseDirectory.toPath().toAbsolutePath().normalize();
		Path deployment = (this.outputDirectory != null) ? this.outputDirectory.toPath()
				: Assembly.defaultDirectory(base, this.environment);
		AwsAccess access = (this.access != null) ? this.access
				: Access.of(this.emulatorPort, this.profile, getLog()::info);

		// What was just built, as deployed
		new Assembly(this.components, base, deployment, getLog());

		// Signed in, before anything is read
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			this.fail("not_connected", "Not signed in to AWS. Connect to AWS, then try again");
		}

		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		Deployer.Deployed deployed;
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			deployed = new Deployer(new Deployer.Configuration(deployment, this.application, Region.of(this.region),
					access).progress(getLog()::info).emulatorAddress(this.emulatorAddress)).deployed(this.asks);
		} catch (Exception ex) {
			this.fail("failed", "Failed to read what is deployed of " + this.application + ": " + ex.getMessage());
			return;
		} finally {
			thread.setContextClassLoader(previous);
		}
		Map<String, Object> answer = new LinkedHashMap<>();
		if (!deployed.isDeployed()) {
			answer.put("status", "not_deployed");
		} else {
			answer.put("status", "deployed");
			if (deployed.address() != null) {
				answer.put("address", deployed.address());
			}
			if (deployed.unanswered() != null) {
				answer.put("unanswered", deployed.unanswered());
			}
			if (deployed.isAdministratorNeeded() != null) {
				answer.put("administratorNeeded", deployed.isAdministratorNeeded());
			}
		}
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
