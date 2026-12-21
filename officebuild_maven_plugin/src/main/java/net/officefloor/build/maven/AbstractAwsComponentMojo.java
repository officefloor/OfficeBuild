package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Parameter;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Deployer;
import software.amazon.awssdk.regions.Region;

/**
 * Goal running a component's plug in with the person's AWS sign in, such as to
 * save a secret they give straight to AWS. Only OfficeAssistant's page runs
 * these, as the person presses, never the AI.
 *
 * @author Daniel Sagenschneider
 */
public abstract class AbstractAwsComponentMojo extends AbstractComponentMojo {

	/**
	 * Status when not signed in to AWS.
	 */
	public static final String NOT_CONNECTED = "not_connected";

	/**
	 * Address the application is served at on AWS Emulator, by a stand in, as
	 * AWS Emulator has no hosting. Never given for AWS.
	 */
	@Parameter(property = "officebuild.emulatorAddress")
	String emulatorAddress;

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
	 * Directory of the deployment, by default under the project.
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
	 * AWS profile to sign in with.
	 */
	@Parameter(property = "officebuild.profile")
	String profile;

	/**
	 * Port of AWS Emulator, given only by tests.
	 */
	@Parameter(property = "officebuild.emulatorPort")
	Integer emulatorPort;

	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	/**
	 * {@link AwsAccess}. Given in tests, otherwise from the profile.
	 */
	AwsAccess access;

	/**
	 * Obtains the access to AWS, signed in.
	 *
	 * @return {@link AwsAccess}.
	 * @throws MojoFailureException If not signed in, as {@link #NOT_CONNECTED}.
	 */
	protected AwsAccess access() throws MojoFailureException {
		AwsAccess access = (this.access != null) ? this.access
				: Access.of(this.emulatorPort, this.profile, getLog()::info);
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			throw this.fail(NOT_CONNECTED, "Not signed in to AWS. Connect to AWS, then try again");
		}
		return access;
	}

	/**
	 * Obtains the {@link Deployer} of what was just built, signed in to AWS.
	 *
	 * @return {@link Deployer}.
	 * @throws MojoFailureException If not signed in, as {@link #NOT_CONNECTED}.
	 */
	protected Deployer deployer() throws MojoFailureException, org.apache.maven.plugin.MojoExecutionException {
		Assembly.checkEnvironment(this.environment);
		Path base = this.baseDirectory.toPath().toAbsolutePath().normalize();
		Path deployment = (this.outputDirectory != null) ? this.outputDirectory.toPath()
				: Assembly.defaultDirectory(base, this.environment);
		new Assembly(this.components, base, deployment, getLog());
		AwsAccess access = this.access();
		return new Deployer(new Deployer.Configuration(deployment, this.application, Region.of(this.region), access)
				.progress(getLog()::info).emulatorAddress(this.emulatorAddress));
	}

}
