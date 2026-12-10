package net.officefloor.build.maven;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Deployer;
import software.amazon.awssdk.regions.Region;

/**
 * <p>
 * Adds a user to the deployed application, or sets a new password for one,
 * optionally as an administrator. Such as a tester joining a team, or someone
 * locked out. No email is sent.
 * <p>
 * Asks for the user name, password and whether an administrator, never showing
 * the password and asking for it twice. Or reads them from
 * <code>OFFICECLOUD_USER_USERNAME</code>, <code>OFFICECLOUD_USER_PASSWORD</code>
 * and <code>OFFICECLOUD_USER_ADMINISTRATOR</code>, such as in CI.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "user", threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class UserMojo extends AbstractMojo {

	/**
	 * Type of the work after deployment that makes users.
	 */
	static final String USERS_WORK = "cognito-users";

	/**
	 * Setting telling it to add a user, rather than the first administrator.
	 */
	static final Map<String, Object> ADD_USER = Map.of("Mode", "user");

	/**
	 * The components: folders, relative to the project, or built jars. The key
	 * command runs first, so the user is added with what was just built.
	 */
	@Parameter(property = "officebuild.components", required = true)
	List<File> components;

	/**
	 * Environment the user is added to.
	 */
	@Parameter(property = "officebuild.environment", defaultValue = "production")
	String environment;

	/**
	 * Directory the deployment was written to. Defaults to
	 * <code>target/officebuild/&lt;environment&gt;</code>.
	 */
	@Parameter(property = "officebuild.outputDirectory")
	File outputDirectory;

	/**
	 * Name of the application.
	 */
	@Parameter(property = "officebuild.application", required = true)
	String application;

	/**
	 * Region of the application.
	 */
	@Parameter(property = "officebuild.region", required = true)
	String region;

	/**
	 * Profile to sign in to AWS with. AWS's usual credentials when not given.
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
	 * Directory of the project.
	 */
	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	/**
	 * Class path of the application, holding the module that makes users.
	 */
	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

	/**
	 * Whether a person may be asked. Not in Maven's batch mode.
	 */
	@Parameter(defaultValue = "${settings.interactiveMode}", readonly = true)
	boolean interactive = true;

	/**
	 * Reaches AWS. Given in tests, otherwise from {@link #profile}.
	 */
	AwsAccess access;

	/**
	 * Reads environment variables. Given in tests.
	 */
	Function<String, String> environmentVariables = System::getenv;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Assembly.checkEnvironment(this.environment);
		Path base = this.baseDirectory.toPath().toAbsolutePath().normalize();
		Path deployment = (this.outputDirectory != null) ? this.outputDirectory.toPath()
				: Assembly.defaultDirectory(base, this.environment);

		// The key command first, so it works from what was just built
		new Assembly(this.components, base, deployment, getLog());
		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			Deployer.Configuration configuration = new Deployer.Configuration(deployment, this.application,
					Region.of(this.region), (this.access != null) ? this.access : Access.of(this.emulatorPort, this.profile, getLog()::info))
					.answers(new Answers(this.environmentVariables, this.interactive, getLog()))
					.progress(getLog()::info);
			new Deployer(configuration).run(USERS_WORK, ADD_USER);
		} catch (IllegalStateException | IllegalArgumentException ex) {
			throw new MojoFailureException(ex.getMessage(), ex);
		} catch (Exception ex) {
			throw new MojoExecutionException("Failed to add the user to " + this.application + ": " + ex.getMessage(),
					ex);
		} finally {
			thread.setContextClassLoader(previous);
		}
	}

}
