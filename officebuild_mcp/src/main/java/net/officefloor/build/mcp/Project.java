package net.officefloor.build.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * <p>
 * The application's project: its folder, and the Maven module that deploys it,
 * found from the <code>officebuild-maven-plugin</code> configuration naming
 * the application.
 * <p>
 * In a project of one module, that module deploys. In a project of several,
 * such as a back end and a front end, it is the back end's module.
 *
 * @author Daniel Sagenschneider
 */
public class Project {

	/**
	 * Deepest folder searched for the deploying module.
	 */
	private static final int SEARCH_DEPTH = 3;

	private static final Pattern APPLICATION = Pattern.compile("<application>\\s*([^<\\s]+)\\s*</application>");

	private static final Pattern REGION = Pattern.compile("<region>\\s*([^<\\s]+)\\s*</region>");

	private final Path folder;

	private final Path module;

	private final String application;

	private final String region;

	/**
	 * Finds the project.
	 *
	 * @param folder Folder of the project.
	 * @return {@link Project}.
	 * @throws IOException           If fails to read the project.
	 * @throws IllegalStateException If no module deploys an application.
	 */
	public static Project find(Path folder) throws IOException {
		Path root = folder.toAbsolutePath().normalize();
		if (!Files.isRegularFile(root.resolve("pom.xml"))) {
			throw new IllegalStateException("No Maven project in " + root + ". Start in the application's project");
		}
		List<Path> poms;
		try (Stream<Path> walk = Files.walk(root, SEARCH_DEPTH)) {
			poms = walk.filter((path) -> path.getFileName().toString().equals("pom.xml"))
					.filter((path) -> !path.toString().contains("node_modules")
							&& !root.relativize(path).toString().startsWith("target"))
					.sorted().toList();
		}
		for (Path pom : poms) {
			String content = Files.readString(pom);
			if (content.contains("officebuild-maven-plugin")) {
				Matcher application = APPLICATION.matcher(content);
				if (application.find()) {
					Matcher region = REGION.matcher(content);
					return new Project(root, pom.getParent(), application.group(1),
							region.find() ? region.group(1) : null);
				}
			}
		}
		throw new IllegalStateException("No module of " + root + " configures officebuild-maven-plugin with the"
				+ " application's name, so nothing says what to deploy");
	}

	/**
	 * Form of an AWS Region's name, such as <code>us-east-1</code>.
	 */
	private static final Pattern REGION_NAME = Pattern.compile("[a-z]{2}(-[a-z]+)+-[0-9]+");

	/**
	 * Sets the AWS Region the application is deployed to, its
	 * <code>&lt;region&gt;</code>, as the person chooses at its first release.
	 * Added after the application's name if not there.
	 *
	 * @param region Name of the Region, such as <code>ap-southeast-2</code>.
	 * @return {@link Project} with the Region.
	 * @throws IOException              If fails to write the project.
	 * @throws IllegalArgumentException If not the name of a Region.
	 */
	public Project setRegion(String region) throws IOException {
		if ((region == null) || !REGION_NAME.matcher(region).matches()) {
			throw new IllegalArgumentException("Not an AWS Region: " + region);
		}
		Path pom = this.module.resolve("pom.xml");
		String content = Files.readString(pom);
		Matcher existing = REGION.matcher(content);
		if (existing.find()) {
			content = content.substring(0, existing.start(1)) + region + content.substring(existing.end(1));
		} else {
			Matcher application = APPLICATION.matcher(content);
			if (!application.find()) {
				throw new IllegalStateException("No application named in " + pom);
			}
			content = content.substring(0, application.end()) + "<region>" + region + "</region>"
					+ content.substring(application.end());
		}
		Files.writeString(pom, content);
		return new Project(this.folder, this.module, this.application, region);
	}

	private Project(Path folder, Path module, String application, String region) {
		this.folder = folder;
		this.module = module;
		this.application = application;
		this.region = region;
	}

	/**
	 * Obtains the folder of the project.
	 *
	 * @return Folder.
	 */
	public Path getFolder() {
		return this.folder;
	}

	/**
	 * Obtains the module that deploys, relative to the project, for Maven's
	 * <code>-pl</code>.
	 *
	 * @return Module, or <code>.</code> if the project itself.
	 */
	public String getModule() {
		String relative = this.folder.relativize(this.module).toString();
		return relative.isEmpty() ? "." : relative;
	}

	/**
	 * Obtains the application's name.
	 *
	 * @return Name.
	 */
	public String getApplication() {
		return this.application;
	}

	/**
	 * Obtains the application's Region.
	 *
	 * @return Region, or <code>null</code> if not configured.
	 */
	public String getRegion() {
		return this.region;
	}

	/**
	 * Obtains the file the deployment writes, giving the application's address.
	 *
	 * @param environment Environment.
	 * @return File.
	 */
	public Path getDeployedFile(String environment) {
		return this.module.resolve("target/officebuild").resolve(environment).resolve("deployed.json");
	}

}
