package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;


/**
 * <p>
 * The key command: puts the application together from the definitions of its
 * components, and writes the stacks to deploy with their manifest.
 * <p>
 * Each component is a folder of the repository, holding its built definition,
 * or a built jar carrying the definition of its version. Shared limits passed,
 * such as too many WAF rules for the CloudFront plan, fail here, naming the
 * components.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "assemble", threadSafe = true, requiresProject = false)
public class AssembleMojo extends AbstractMojo {

	/**
	 * The components: folders, relative to the project, or built jars.
	 */
	@Parameter(property = "officebuild.components", required = true)
	List<File> components;

	/**
	 * Environment the application is put together for.
	 */
	@Parameter(property = "officebuild.environment", defaultValue = "production")
	String environment;

	/**
	 * Directory to write the stacks and manifest to. Defaults to
	 * <code>target/officebuild/&lt;environment&gt;</code>.
	 */
	@Parameter(property = "officebuild.outputDirectory")
	File outputDirectory;

	/**
	 * Directory of the project, which component folders are relative to.
	 */
	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Assembly.checkEnvironment(this.environment);
		Path base = (this.baseDirectory != null) ? this.baseDirectory.toPath() : Path.of("").toAbsolutePath();
		Path output = (this.outputDirectory != null) ? this.outputDirectory.toPath()
				: Assembly.defaultDirectory(base, this.environment);
		new Assembly(this.components, base, output, getLog());
	}

}
