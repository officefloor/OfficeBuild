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

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Deployer;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Saves what is deployed of the application into a folder: every branch of
 * the code's repository, each part's data as seed data, and the names of the
 * secrets the person gave. Never a secret's value or a password, which
 * <code>officebuild:restore</code> asks for again.
 * <p>
 * For the end to end tests for now, which save a stage once reached and
 * restore it in place of replaying every step. Answers one line starting
 * {@link #ANSWER_LINE}, with its <code>status</code>: <code>saved</code>,
 * <code>not_connected</code> or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "save", threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class SaveMojo extends AbstractMojo {

	/**
	 * Start of the line answering the outcome.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_SAVE ";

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

	@Parameter(property = "officebuild.saved", required = true)
	File saved;

	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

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
			fail(this, ANSWER_LINE, "not_connected", "Not signed in to AWS. Connect to AWS, then try again");
		}

		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			new Deployer(new Deployer.Configuration(deployment, this.application, Region.of(this.region), access)
					.progress(getLog()::info)).save(this.saved.toPath().toAbsolutePath());
		} catch (Exception ex) {
			fail(this, ANSWER_LINE, "failed", "Failed to save " + this.application + ": " + ex.getMessage());
			return;
		} finally {
			thread.setContextClassLoader(previous);
		}
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", "saved");
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
	}

	/**
	 * Answers a failure, then fails.
	 *
	 * @param mojo       Mojo failing.
	 * @param answerLine Start of its answer line.
	 * @param status     Status.
	 * @param message    Message.
	 * @throws MojoFailureException Always.
	 */
	static void fail(AbstractMojo mojo, String answerLine, String status, String message)
			throws MojoFailureException {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", status);
		answer.put("message", message);
		mojo.getLog().info(answerLine + mapper.writeValueAsString(answer));
		throw new MojoFailureException(message);
	}

}
