package net.officefloor.build.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * The application's components that have an MCP server of their own, such as a
 * front end, read from the application's settings file,
 * <code>officecloud.json</code>, in the project's folder.
 * <p>
 * Each names its folder and the command starting its MCP server, where
 * <code>${folder}</code> is replaced with the component's folder:
 *
 * <pre>
 * { "components": [ { "name": "web", "folder": "web",
 *     "server": { "command": "pnpm", "args": [ "exec", "officecloud-vite-mcp", "${folder}" ] } } ] }
 * </pre>
 *
 * The back end, built with Maven, needs no entry.
 *
 * @author Daniel Sagenschneider
 */
public class Components {

	/**
	 * Name of the application's settings file.
	 */
	public static final String SETTINGS_FILE = "officecloud.json";

	/**
	 * A component with an MCP server of its own.
	 */
	public static class Component {

		private final String name;

		private final Path folder;

		private final String command;

		private final List<String> arguments;

		private Component(String name, Path folder, String command, List<String> arguments) {
			this.name = name;
			this.folder = folder;
			this.command = command;
			this.arguments = arguments;
		}

		/**
		 * Obtains the name, prefixing its tools.
		 *
		 * @return Name.
		 */
		public String getName() {
			return this.name;
		}

		/**
		 * Obtains the folder.
		 *
		 * @return Folder.
		 */
		public Path getFolder() {
			return this.folder;
		}

		/**
		 * Obtains the command starting its MCP server.
		 *
		 * @return Command.
		 */
		public String getCommand() {
			return this.command;
		}

		/**
		 * Obtains the arguments of the command.
		 *
		 * @return Arguments.
		 */
		public List<String> getArguments() {
			return this.arguments;
		}
	}

	/**
	 * Reads the components.
	 *
	 * @param project Folder of the project.
	 * @return {@link Component} instances, in the order to build them. None if
	 *         there is no settings file.
	 * @throws IOException              If fails to read.
	 * @throws IllegalArgumentException If the settings are not as expected.
	 */
	public static List<Component> read(Path project) throws IOException {
		Path file = project.resolve(SETTINGS_FILE);
		if (!Files.isRegularFile(file)) {
			return List.of();
		}
		JsonNode settings = new ObjectMapper().readTree(Files.readString(file));
		List<Component> components = new ArrayList<>();
		for (JsonNode entry : settings.path("components")) {
			String name = entry.path("name").asString("");
			if (!name.matches("[a-z][a-z0-9-]*")) {
				throw new IllegalArgumentException(SETTINGS_FILE + " names a component '" + name
						+ "'. Use lower case letters, digits and hyphens");
			}
			Path folder = project.resolve(entry.path("folder").asString(name)).normalize();
			if (!folder.startsWith(project)) {
				throw new IllegalArgumentException("Component " + name + " must be in the project's folder");
			}
			String command = entry.path("server").path("command").asString("");
			if (command.isBlank()) {
				throw new IllegalArgumentException("Component " + name + " needs the command of its MCP server");
			}
			List<String> arguments = new ArrayList<>();
			for (JsonNode argument : entry.path("server").path("args")) {
				arguments.add(argument.asString().replace("${folder}", folder.toString()));
			}
			components.add(new Component(name, folder, command, List.copyOf(arguments)));
		}
		return components;
	}

	/**
	 * All access is static.
	 */
	private Components() {
	}

}
