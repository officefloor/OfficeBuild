package net.officefloor.build.maven;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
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
 * Reads the migrations applied to the live application's database, from its
 * Flyway history, only reading, so a release's migrations can be checked
 * against what is live with <code>officebuild:schema</code>. Nothing is
 * changed. Connecting to DSQL needs the full sign in.
 * <p>
 * Answers one line, <code>OFFICEBUILD_HISTORY</code> then JSON, with a fixed
 * status: <code>read</code>, with <code>applied</code>, each migration with its
 * <code>version</code>, <code>script</code> and <code>checksum</code>, in the
 * order applied, none when the application has no database yet, or
 * <code>not_deployed</code>. Failing, the status is <code>not_connected</code>
 * or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "history", threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class HistoryMojo extends AbstractMojo {

	/**
	 * Start of the line answering the migrations applied.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_HISTORY ";

	/**
	 * Key of the migrations applied, in what the database's work reads.
	 */
	static final String APPLIED = "applied";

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
		List<Map<String, Object>> kept;
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			kept = new Deployer(new Deployer.Configuration(deployment, this.application, Region.of(this.region),
					access).progress(getLog()::info)).read();
		} catch (Exception ex) {
			this.fail("failed", "Failed to read the migrations applied to " + this.application + ": " + ex.getMessage());
			return;
		} finally {
			thread.setContextClassLoader(previous);
		}
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer(kept)));
	}

	/**
	 * Answers the migrations applied, from what the work after deployment keeps.
	 *
	 * @param kept What each work keeps, or <code>null</code> when not deployed.
	 * @return Answer.
	 */
	static Map<String, Object> answer(List<Map<String, Object>> kept) {
		Map<String, Object> answer = new LinkedHashMap<>();
		if (kept == null) {
			answer.put("status", "not_deployed");
			return answer;
		}
		List<Object> applied = new ArrayList<>();
		for (Map<String, Object> each : kept) {
			if (each.get(APPLIED) instanceof List<?> migrations) {
				applied.addAll(migrations);
			}
		}
		answer.put("status", "read");
		answer.put(APPLIED, applied);
		return answer;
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
