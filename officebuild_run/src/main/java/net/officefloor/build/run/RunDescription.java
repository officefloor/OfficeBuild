package net.officefloor.build.run;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.Upload;
import net.officefloor.cloud.cloudformation.ComponentDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * What to run of an application locally: its name, its components, the class
 * path of its function and its folder. Each build writes it, from the
 * configuration of <code>officebuild-maven-plugin</code>, so the black box
 * tests and an IDE run exactly what <code>officebuild:run</code> runs, without
 * repeating it.
 *
 * @author Daniel Sagenschneider
 */
public class RunDescription {

	/**
	 * File, under the project's <code>target</code>, the build writes.
	 */
	public static final String FILE = "officebuild/application.json";

	/**
	 * Folder, under the project's <code>target</code>, of the deployment written
	 * to run locally.
	 */
	public static final String LOCAL_DEPLOYMENT = "officebuild/local";

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * Finds the application's folder: the nearest folder holding its
	 * <code>seed</code> or <code>changes</code>, from the project upwards, or
	 * the project itself.
	 *
	 * @param project Folder of the project.
	 * @return Application's folder.
	 */
	public static Path findApplicationFolder(Path project) {
		Path start = project.toAbsolutePath().normalize();
		for (Path folder = start; folder != null; folder = folder.getParent()) {
			if (Files.isDirectory(folder.resolve("seed")) || Files.isDirectory(folder.resolve("changes"))) {
				return folder;
			}
		}
		return start;
	}

	/**
	 * Obtains the folder of a component's built files: the folder holding its
	 * <code>.officecloud</code> definition, such as a front end's
	 * <code>dist</code>.
	 *
	 * @param location Where the component is.
	 * @return Folder of its files, or <code>null</code> if not found.
	 */
	public static Path filesFolder(Path location) {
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

	/**
	 * Finds the description the build wrote, in the folder or a project
	 * directly in it, such as <code>app</code> of the application's folder.
	 *
	 * @param folder Folder to look in.
	 * @return {@link RunDescription}.
	 * @throws Exception If not found, saying to build first.
	 */
	public static RunDescription find(Path folder) throws Exception {
		Path start = folder.toAbsolutePath().normalize();
		List<Path> candidates = new ArrayList<>(List.of(start.resolve("target").resolve(FILE)));
		if (Files.isDirectory(start)) {
			try (var children = Files.list(start)) {
				children.filter(Files::isDirectory).sorted()
						.forEach((child) -> candidates.add(child.resolve("target").resolve(FILE)));
			}
		}
		for (Path candidate : candidates) {
			if (Files.isRegularFile(candidate)) {
				return read(candidate);
			}
		}
		throw new IllegalStateException("Nothing describes the application to run in " + start
				+ ". Build it first, such as with mvn install");
	}

	/**
	 * Reads a description.
	 *
	 * @param file File the build wrote.
	 * @return {@link RunDescription}.
	 * @throws Exception If fails to read.
	 */
	public static RunDescription read(Path file) throws Exception {
		JsonNode json = mapper.readTree(Files.readString(file));
		List<Path> components = new ArrayList<>();
		json.path("components").forEach((component) -> components.add(Path.of(component.asString())));
		List<String> classPath = new ArrayList<>();
		json.path("classPath").forEach((entry) -> classPath.add(entry.asString()));
		return new RunDescription(json.path("application").asString(), components, classPath,
				Path.of(json.path("applicationFolder").asString()), Path.of(json.path("project").asString()));
	}

	private final String application;

	private final List<Path> components;

	private final List<String> classPath;

	private final Path applicationFolder;

	private final Path project;

	/**
	 * Instantiate.
	 *
	 * @param application       Name of the application, naming its stacks.
	 * @param components        Folders or built jars of its components.
	 * @param classPath         Class path of its function.
	 * @param applicationFolder Folder holding its <code>seed</code> and
	 *                          <code>changes</code>.
	 * @param project           Folder of the project running it.
	 */
	public RunDescription(String application, List<Path> components, List<String> classPath, Path applicationFolder,
			Path project) {
		this.application = application;
		this.components = List.copyOf(components);
		this.classPath = List.copyOf(classPath);
		this.applicationFolder = applicationFolder;
		this.project = project;
	}

	/**
	 * Writes the description, under the project's <code>target</code>.
	 *
	 * @return File written.
	 * @throws Exception If fails to write.
	 */
	public Path write() throws Exception {
		Map<String, Object> json = new LinkedHashMap<>();
		json.put("application", this.application);
		json.put("components", this.components.stream().map(Path::toString).toList());
		json.put("classPath", this.classPath);
		json.put("applicationFolder", this.applicationFolder.toString());
		json.put("project", this.project.toString());
		Path file = this.project.resolve("target").resolve(FILE);
		Files.createDirectories(file.getParent());
		Files.writeString(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(json));
		return file;
	}

	/**
	 * Obtains the name of the application.
	 *
	 * @return Name of the application.
	 */
	public String getApplication() {
		return this.application;
	}

	/**
	 * Obtains the folder holding its <code>seed</code> and
	 * <code>changes</code>.
	 *
	 * @return Application's folder.
	 */
	public Path getApplicationFolder() {
		return this.applicationFolder;
	}

	/**
	 * Obtains the folder of the project running it.
	 *
	 * @return Project's folder.
	 */
	public Path getProject() {
		return this.project;
	}

	/**
	 * Puts the application together from its components, as the key command
	 * does, writes the deployment to run locally, and gives the
	 * {@link LocalRun.Configuration} running it.
	 *
	 * @param work     Folder for the run's own files.
	 * @param progress Receives what is being done.
	 * @return {@link LocalRun.Configuration}, with its seed data from
	 *         <code>seed</code>.
	 * @throws Exception If a component is missing, they do not fit together, or
	 *                   a front end is not built.
	 */
	public LocalRun.Configuration configure(Path work, Consumer<String> progress) throws Exception {

		// Each component's definition
		List<ComponentDefinition> definitions = new ArrayList<>();
		Map<String, Path> locations = new LinkedHashMap<>();
		for (Path location : this.components) {
			ComponentDefinition definition = ComponentDefinition.find(location);
			progress.accept("Component " + definition.getComponent() + " from " + location);
			definitions.add(definition);
			locations.put(definition.getComponent(), location);
		}

		// Put together, with the stacks written to run locally
		ApplicationAssembly assembly = new ApplicationAssembly(definitions);
		Path deployment = this.project.resolve("target").resolve(LOCAL_DEPLOYMENT);
		for (Path file : assembly.write(deployment)) {
			progress.accept("Wrote " + file);
		}

		// Run, serving the front end's built files
		LocalRun.Configuration configuration = new LocalRun.Configuration(deployment, this.application,
				this.classPath, this.applicationFolder.resolve("seed"), work).progress(progress);
		for (Upload upload : assembly.getTemplate().getUploads()) {
			if (Upload.FILES.equals(upload.getType())) {
				Path location = locations.get(upload.getComponent());
				Path files = (location == null) ? null : filesFolder(location);
				if (files == null) {
					throw new IllegalStateException("No built files of " + upload.getComponent() + ". Build it first");
				}
				configuration.frontEnd(files);
			}
		}
		return configuration;
	}

}
