package net.officefloor.build.maven;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.cloud.cloudformation.Upload;
import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.CodeArchive;
import net.officefloor.build.deployer.Deployer;
import software.amazon.awssdk.regions.Region;

/**
 * <p>
 * Deploys the application into an AWS account: runs the key command, packages
 * this project's code archive, then deploys through CloudFormation change sets.
 * <p>
 * Run it in the project of the application's back end, which knows its
 * libraries. Secrets to provide are read from environment variables named
 * <code>OFFICECLOUD_SECRET_&lt;NAME&gt;</code>, and never logged.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "deploy", threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class DeployMojo extends AbstractMojo {

	/**
	 * Prefix of the environment variables giving secrets to provide.
	 */
	public static final String SECRET_VARIABLE_PREFIX = "OFFICECLOUD_SECRET_";

	/**
	 * File written once deployed, giving the application's address.
	 */
	public static final String DEPLOYED_FILE = "deployed.json";

	/**
	 * The components: folders, relative to the project, or built jars.
	 */
	@Parameter(property = "officebuild.components", required = true)
	List<File> components;

	/**
	 * Environment deployed.
	 */
	@Parameter(property = "officebuild.environment", defaultValue = "production")
	String environment;

	/**
	 * Directory to write the deployment to. Defaults to
	 * <code>target/officebuild/&lt;environment&gt;</code>.
	 */
	@Parameter(property = "officebuild.outputDirectory")
	File outputDirectory;

	/**
	 * Name of the application, naming its stacks.
	 */
	@Parameter(property = "officebuild.application", required = true)
	String application;

	/**
	 * Region of the application.
	 */
	@Parameter(property = "officebuild.region", required = true)
	String region;

	/**
	 * Profile to sign in to AWS with, such as one from
	 * <code>aws configure sso</code>. AWS's usual credentials when not given.
	 */
	@Parameter(property = "officebuild.profile")
	String profile;

	/**
	 * ARN of the role CloudFormation takes to make the application's resources,
	 * so the caller needs only to pass it, as the release pipeline's build does.
	 * The caller's own rights when not given.
	 */
	@Parameter(property = "officebuild.deployRole")
	String deployRole;

	/**
	 * ARN of the permissions boundary every role the application's stacks make
	 * carries, as the release pipeline's build gives. None when not given.
	 */
	@Parameter(property = "officebuild.permissionsBoundary")
	String permissionsBoundary;

	/**
	 * Address the application is served at on AWS Emulator, by a stand in, as
	 * AWS Emulator has no hosting. Never given for AWS.
	 */
	@Parameter(property = "officebuild.emulatorAddress")
	String emulatorAddress;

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
	 * Class path of this project when running: its classes and libraries.
	 */
	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

	/**
	 * Whether a person may be asked, such as for the first administrator's
	 * password. Not in Maven's batch mode.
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
		Path output = (this.outputDirectory != null) ? this.outputDirectory.toPath()
				: Assembly.defaultDirectory(base, this.environment);

		// The key command first, so what is deployed matches what was built
		Assembly assembled = new Assembly(this.components, base, output, getLog());

		// Each component's built artifact
		Deployer.Configuration configuration;
		try {
			configuration = new Deployer.Configuration(output, this.application, Region.of(this.region),
					(this.access != null) ? this.access : Access.of(this.emulatorPort, this.profile, getLog()::info));
		} catch (IllegalArgumentException ex) {
			throw new MojoFailureException(ex.getMessage(), ex);
		}
		for (Map.Entry<String, Path> artifact : this.artifacts(assembled, base, output).entrySet()) {
			configuration.artifact(artifact.getKey(), artifact.getValue());
		}
		configuration.providedSecrets(
				(name) -> Optional.ofNullable(this.environmentVariables.apply(secretVariable(name))));
		configuration.answers(new Answers(this.environmentVariables, this.interactive, getLog()));
		configuration.progress(getLog()::info);
		configuration.deployRole(this.deployRole);
		configuration.permissionsBoundary(this.permissionsBoundary);
		configuration.emulatorAddress(this.emulatorAddress);

		// Deploy, finding the work after deployment in the modules the application uses
		Deployer.Result result;
		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		try (URLClassLoader modules = applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			result = new Deployer(configuration).deploy();
		} catch (IllegalStateException | IllegalArgumentException ex) {
			throw new MojoFailureException(ex.getMessage(), ex);
		} catch (Exception ex) {
			throw new MojoExecutionException("Failed to deploy " + this.application + ": " + ex.getMessage(), ex);
		} finally {
			thread.setContextClassLoader(previous);
		}

		// Where it is, for the person and for checks run after
		Map<String, Object> deployed = new LinkedHashMap<>();
		deployed.put("Application", this.application);
		deployed.put("Region", this.region);
		result.getAddress().ifPresent((address) -> deployed.put("Address", address));
		// What is still to do, such as adding the first administrator
		deployed.put("Unanswered", result.getUnanswered());
		try {
			Files.writeString(output.resolve(DEPLOYED_FILE),
					new tools.jackson.databind.ObjectMapper().writeValueAsString(deployed));
		} catch (Exception ex) {
			throw new MojoExecutionException("Failed to write " + DEPLOYED_FILE, ex);
		}
		result.getAddress().ifPresent((address) -> getLog().info("Application is at " + address));
	}

	/**
	 * Creates the {@link ClassLoader} of the application's modules, such as email
	 * and sign in, which provide the work they described to run after deployment.
	 * The plugin's own classes come first, so both share the deployer's types.
	 */
	static URLClassLoader applicationClassLoader(List<String> classpathElements) throws MojoExecutionException {
		List<URL> urls = new ArrayList<>();
		for (String element : classpathElements) {
			try {
				urls.add(Path.of(element).toUri().toURL());
			} catch (Exception ex) {
				throw new MojoExecutionException("Invalid class path entry " + element, ex);
			}
		}
		return new URLClassLoader(urls.toArray(URL[]::new), DeployMojo.class.getClassLoader());
	}

	/**
	 * Obtains each component's built artifact: this project's code archive, and
	 * the folders of front ends.
	 */
	Map<String, Path> artifacts(Assembly assembled, Path base, Path output)
			throws MojoExecutionException, MojoFailureException {
		Map<String, Path> artifacts = new LinkedHashMap<>();
		for (Upload upload : assembled.assembly.getTemplate().getUploads()) {
			String component = upload.getComponent();
			Path location = assembled.locations.get(component);
			if (Upload.LAMBDA_CODE.equals(upload.getType())) {
				if ((location == null) || !location.toAbsolutePath().normalize().equals(base)) {
					throw new MojoFailureException("Code of " + component + " is packaged in its own project. Run "
							+ "officebuild:deploy in " + location);
				}
				List<Path> classPath = new ArrayList<>();
				for (String element : this.classpathElements) {
					classPath.add(Path.of(element));
				}
				try {
					Path archive = CodeArchive.write(classPath, output.resolve("code").resolve(component + ".zip"));
					getLog().info("Packaged code of " + component + " in " + archive);
					artifacts.put(component, archive);
				} catch (Exception ex) {
					throw new MojoExecutionException("Failed to package the code of " + component, ex);
				}
			} else if (Upload.FILES.equals(upload.getType())) {
				Path folder = (location == null) ? null : Assembly.filesFolder(location);
				if (folder == null) {
					throw new MojoFailureException("No built files of " + component + ". Build it first");
				}
				artifacts.put(component, folder);
			}
		}
		return artifacts;
	}

	/**
	 * Obtains the environment variable giving a secret to provide.
	 *
	 * @param name Name of the secret, such as
	 *             <code>cognito.provider.google.client_secret</code>.
	 * @return Environment variable, such as
	 *         <code>OFFICECLOUD_SECRET_COGNITO_PROVIDER_GOOGLE_CLIENT_SECRET</code>.
	 */
	public static String secretVariable(String name) {
		return SECRET_VARIABLE_PREFIX + name.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT);
	}

}
