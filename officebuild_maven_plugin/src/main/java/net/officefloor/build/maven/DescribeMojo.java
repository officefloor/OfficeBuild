package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * <p>
 * Writes an OfficeFloor application's component definition into its built
 * classes, so its jar carries the infrastructure of its own version.
 * <p>
 * Runs OfficeCloud's <code>describe</code> at the OfficeCloud version of the
 * platform this plugin is released with. So an application names only
 * OfficeBuild's version, for both the platform and this plugin.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "describe", defaultPhase = LifecyclePhase.PROCESS_CLASSES, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class DescribeMojo extends AbstractMojo {

	/**
	 * Name of the component. Defaults to the artifact id, in lower case with
	 * hyphens.
	 */
	@Parameter(property = "officebuild.component")
	String component;

	/**
	 * OfficeFloor properties to compile with, such as
	 * <code>officecloud.lambda.name</code>.
	 */
	@Parameter
	Map<String, String> properties;

	/**
	 * Artifact id, for the default component name.
	 */
	@Parameter(defaultValue = "${project.artifactId}", readonly = true)
	String artifactId;

	/**
	 * Built classes, where the definition is written, so it is in the jar.
	 */
	@Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true)
	File outputDirectory;

	/**
	 * Run time class path of the application.
	 */
	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

	/**
	 * The application's components, as <code>officebuild:run</code> takes
	 * them. Given, with the application, the build also describes what to run,
	 * so the black box tests and an IDE run it the same way.
	 */
	@Parameter(property = "officebuild.components")
	List<File> components;

	/**
	 * Name of the application.
	 */
	@Parameter(property = "officebuild.application")
	String application;

	/**
	 * Directory of the project.
	 */
	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		net.officefloor.cloud.maven.DescribeMojo.describe(this.component, this.properties, this.artifactId,
				this.outputDirectory, this.classpathElements, getLog());

		// What to run, for the black box tests and an IDE
		if ((this.components != null) && !this.components.isEmpty() && (this.application != null)) {
			try {
				Path written = RunMojo.description(this.components, this.application, this.classpathElements,
						this.baseDirectory, null).write();
				getLog().info("Described running " + this.application + " in " + written);
			} catch (Exception ex) {
				throw new MojoExecutionException("Failed to describe running " + this.application, ex);
			}
		}
	}

}
