package net.officefloor.build.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * <p>
 * Starts a new application from the {@link Template}, and renames one, as
 * fixed steps with no AI.
 * <p>
 * Each application is a folder of the work folder, named as the application
 * is named in AWS. Seeding unpacks the template beside it, writes in this
 * OfficeBuild's platform version and the application's name, then moves it
 * into place. So a half seeded application is never seen as one.
 * <p>
 * Each step answers a {@link Status}, never words, so the caller knows what
 * happened and chooses what the person is told.
 *
 * @author Daniel Sagenschneider
 */
public class Seeding {

	/**
	 * What seeding or renaming did.
	 */
	public enum Status {

		/**
		 * The application was seeded.
		 */
		SEEDED,

		/**
		 * The application was renamed.
		 */
		RENAMED,

		/**
		 * The name is not lower case letters, digits and hyphens, starting with
		 * a letter, up to 40 long.
		 */
		NAME_NOT_VALID,

		/**
		 * An application of the name already exists.
		 */
		ALREADY_EXISTS,

		/**
		 * The application to rename does not exist.
		 */
		NOT_FOUND,

		/**
		 * Maven could not unpack the template, such as when it is not in the
		 * Maven repository and Maven Central can not be reached.
		 */
		UNPACK_FAILED,

		/**
		 * The template names another version of the front end's Vite plugin than
		 * the platform. The template must be released again.
		 */
		PLUGIN_NOT_MATCHING,

		/**
		 * Anything else, such as a file that could not be written.
		 */
		FAILED
	}

	/**
	 * Names an application may have, as the deployer accepts them.
	 */
	public static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,39}");

	/**
	 * Start of the folder an application is seeded in, before it is moved into
	 * place. Starts with a dot, so it is never listed as an application.
	 */
	static final String SEEDING_PREFIX = ".seeding-";

	/**
	 * The Vite plugin, in the front end's <code>package.json</code>.
	 */
	private static final String VITE_PLUGIN = "@officefloor/officecloud-vite";

	/**
	 * The platform's version in the application's <code>pom.xml</code>.
	 */
	private static final Pattern PLATFORM_VERSION = Pattern
			.compile("(<officebuild-version>)\\s*[^<\\s]*\\s*(</officebuild-version>)");

	/**
	 * The application's name in the module deploying it.
	 */
	private static final Pattern APPLICATION = Pattern.compile("(<application>)\\s*[^<\\s]*\\s*(</application>)");

	/**
	 * JSON mapper.
	 */
	private static final JsonMapper mapper = JsonMapper.builder().build();

	/**
	 * {@link Template}.
	 */
	private final Template template;

	/**
	 * {@link Maven}.
	 */
	private final Maven maven;

	/**
	 * Instantiate.
	 *
	 * @param template {@link Template}.
	 * @param maven    {@link Maven}, which unpacks the template.
	 */
	public Seeding(Template template, Maven maven) {
		this.template = template;
		this.maven = maven;
	}

	/**
	 * Indicates whether the name is one an application may have.
	 *
	 * @param name Name.
	 * @return <code>true</code> if valid.
	 */
	public static boolean isValidName(String name) {
		return (name != null) && NAME.matcher(name).matches();
	}

	/**
	 * Seeds a new application from the template.
	 *
	 * @param work   Work folder, holding a folder for each application.
	 * @param name   Name of the application, and of its folder.
	 * @param output Receives each line Maven writes.
	 * @return {@link Status}.
	 */
	public Status seed(Path work, String name, Consumer<String> output) {
		if (!isValidName(name)) {
			return Status.NAME_NOT_VALID;
		}
		Path folder = work.resolve(name);
		if (Files.exists(folder)) {
			return Status.ALREADY_EXISTS;
		}
		Path seeding = work.resolve(SEEDING_PREFIX + name);
		Path run = null;
		try {
			delete(seeding); // left by an earlier try that stopped part way

			// Maven run elsewhere, as it leaves a folder where it runs
			run = Files.createTempDirectory("officebuild-seeding");
			int exit = this.maven.run(run, this.template.unpackArguments(seeding), Map.of(), output);
			if ((exit != 0) || !Files.isRegularFile(seeding.resolve("pom.xml"))) {
				return Status.UNPACK_FAILED;
			}

			// The template must name the platform's Vite plugin, as its lock file holds it
			Path packageJson = seeding.resolve("web").resolve("package.json");
			if (Files.isRegularFile(packageJson)) {
				JsonNode json = mapper.readTree(Files.readString(packageJson));
				JsonNode plugin = json.path("devDependencies").path(VITE_PLUGIN);
				if (plugin.isMissingNode()) {
					plugin = json.path("dependencies").path(VITE_PLUGIN);
				}
				if (!this.template.vitePluginVersion().equals(plugin.asString(null))) {
					return Status.PLUGIN_NOT_MATCHING;
				}
			}

			// The platform of this OfficeBuild, and the application's name
			if (!replace(seeding.resolve("pom.xml"), PLATFORM_VERSION, this.template.platformVersion())) {
				return Status.FAILED;
			}
			if (!replace(deployingPom(seeding), APPLICATION, name)) {
				return Status.FAILED;
			}

			// Into place, so it is seen only once whole
			Files.move(seeding, folder, StandardCopyOption.ATOMIC_MOVE);
			return Status.SEEDED;

		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return Status.FAILED;
		} catch (Exception ex) {
			return Status.FAILED;
		} finally {
			deleteQuietly(seeding);
			deleteQuietly(run);
		}
	}

	/**
	 * Renames an application: its folder, and its name in the module deploying
	 * it. Only for an application not yet deployed, as its name names everything
	 * deployed for it in AWS.
	 *
	 * @param work Work folder, holding a folder for each application.
	 * @param from Current name of the application.
	 * @param to   New name of the application.
	 * @return {@link Status}.
	 */
	public static Status rename(Path work, String from, String to) {
		if (!isValidName(from) || !isValidName(to)) {
			return Status.NAME_NOT_VALID;
		}
		Path current = work.resolve(from);
		if (!Files.isDirectory(current)) {
			return Status.NOT_FOUND;
		}
		Path renamed = work.resolve(to);
		if (Files.exists(renamed)) {
			return Status.ALREADY_EXISTS;
		}
		Path pom = null;
		String original = null;
		try {
			pom = deployingPom(current);
			original = Files.readString(pom, StandardCharsets.UTF_8);
			if (!replace(pom, APPLICATION, to)) {
				return Status.FAILED;
			}
			Files.move(current, renamed, StandardCopyOption.ATOMIC_MOVE);
			return Status.RENAMED;
		} catch (Exception ex) {
			// Keep the name it had, as the folder was not moved
			if ((original != null) && Files.isDirectory(current)) {
				try {
					Files.writeString(pom, original, StandardCharsets.UTF_8);
				} catch (IOException ignored) {
					// Already failed
				}
			}
			return Status.FAILED;
		}
	}

	/**
	 * Obtains the <code>pom.xml</code> of the module deploying the application,
	 * which holds its name.
	 */
	private static Path deployingPom(Path folder) throws IOException {
		Project project = Project.find(folder);
		return project.getFolder().resolve(project.getModule()).resolve("pom.xml");
	}

	/**
	 * Replaces the value of the one element in a <code>pom.xml</code>.
	 *
	 * @return <code>true</code> if there is exactly one, and it was replaced.
	 */
	private static boolean replace(Path pom, Pattern element, String value) throws IOException {
		String content = Files.readString(pom, StandardCharsets.UTF_8);
		Matcher matcher = element.matcher(content);
		if (!matcher.find()) {
			return false;
		}
		int start = matcher.start();
		int end = matcher.end();
		String opening = matcher.group(1);
		String closing = matcher.group(2);
		if (matcher.find()) {
			return false; // only one is expected
		}
		Files.writeString(pom, content.substring(0, start) + opening + value + closing + content.substring(end),
				StandardCharsets.UTF_8);
		return true;
	}

	/**
	 * Deletes a folder and all in it, if it exists.
	 */
	private static void delete(Path folder) throws IOException {
		if ((folder == null) || !Files.exists(folder)) {
			return;
		}
		try (Stream<Path> walk = Files.walk(folder)) {
			for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
				Files.delete(path);
			}
		}
	}

	/**
	 * Deletes a folder, ignoring any failure, as it is only tidying.
	 */
	private static void deleteQuietly(Path folder) {
		try {
			delete(folder);
		} catch (IOException ignored) {
			// Only tidying
		}
	}

}
