package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.Log;

import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.ComponentDefinition;

/**
 * The key command's steps, shared by the goals: finds each component's
 * definition, puts the application together, and writes the deployment.
 *
 * @author Daniel Sagenschneider
 */
class Assembly {

	/**
	 * Default directory of a deployment, under the project.
	 *
	 * @param base        Directory of the project.
	 * @param environment Environment.
	 * @return Directory.
	 */
	static Path defaultDirectory(Path base, String environment) {
		return base.resolve("target").resolve("officebuild").resolve(environment);
	}

	/**
	 * Checks the environment's name.
	 *
	 * @param environment Environment.
	 * @throws MojoFailureException If not valid.
	 */
	static void checkEnvironment(String environment) throws MojoFailureException {
		if ((environment == null) || !environment.matches("[a-z][a-z0-9-]{0,19}")) {
			throw new MojoFailureException(
					"Environment must be lower case letters, digits and hyphens, starting with a letter: " + environment);
		}
	}

	/**
	 * Where each component was found, by its name.
	 */
	final Map<String, Path> locations = new LinkedHashMap<>();

	/**
	 * The application put together.
	 */
	final ApplicationAssembly assembly;

	/**
	 * Directory the deployment was written to.
	 */
	final Path directory;

	/**
	 * Puts the application together and writes the deployment.
	 *
	 * @param components Components: folders relative to the project, or built
	 *                   jars.
	 * @param base       Directory of the project.
	 * @param directory  Directory to write the deployment to.
	 * @param log        {@link Log}.
	 * @throws MojoExecutionException If fails to write.
	 * @throws MojoFailureException   If a component is missing or they do not fit
	 *                                together.
	 */
	Assembly(List<File> components, Path base, Path directory, Log log)
			throws MojoExecutionException, MojoFailureException {

		// Each component's definition
		List<ComponentDefinition> definitions = new ArrayList<>();
		for (File component : components) {
			Path location = (component.isAbsolute() ? component.toPath() : base.resolve(component.toPath())).normalize();
			try {
				ComponentDefinition definition = ComponentDefinition.find(location);
				log.info("Component " + definition.getComponent() + " from " + location);
				definitions.add(definition);
				this.locations.put(definition.getComponent(), location);
			} catch (Exception ex) {
				throw new MojoFailureException(ex.getMessage(), ex);
			}
		}

		// Put together, with the shared parts worked out and checked
		try {
			this.assembly = new ApplicationAssembly(definitions);
		} catch (IllegalStateException | IllegalArgumentException ex) {
			throw new MojoFailureException(ex.getMessage(), ex);
		}

		// Stacks and manifest for the deployer
		this.directory = directory;
		try {
			for (Path file : this.assembly.write(directory)) {
				log.info("Wrote " + file);
			}
		} catch (Exception ex) {
			throw new MojoExecutionException("Failed to write the deployment to " + directory, ex);
		}
	}

	/**
	 * Obtains the folder of a component's built files: the folder holding its
	 * <code>.officecloud</code> definition, such as a front end's
	 * <code>dist</code>.
	 *
	 * @param location Where the component was found.
	 * @return Folder of its files, or <code>null</code> if not found.
	 */
	static Path filesFolder(Path location) {
		if (!Files.isDirectory(location)) {
			return null;
		}
		for (String relative : ComponentDefinition.FOLDER_LOCATIONS) {
			Path file = location.resolve(relative);
			if (Files.isRegularFile(file) && file.getParent().getFileName().toString().equals(".officecloud")) {
				return file.getParent().getParent();
			}
		}
		return null;
	}

}
