package net.officefloor.build.maven;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.officefloor.cloud.cloudformation.ComponentInstallContext;
import net.officefloor.cloud.cloudformation.ComponentInstaller;
import net.officefloor.cloud.cloudformation.ComponentNeed;
import net.officefloor.cloud.cloudformation.ComponentSettings;
import net.officefloor.cloud.cloudformation.ComponentValue;
import net.officefloor.cloud.cloudformation.ComponentValuesContext;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs the plug ins of the components an application uses: their installers,
 * needs and values, keeping each component's settings in a file of its own, as
 * {@link ComponentSettings} says.
 *
 * @author Daniel Sagenschneider
 */
public class ComponentPlugIns {

	/**
	 * Entry of a component's description in its jar.
	 */
	public static final String DESCRIPTION_ENTRY = "META-INF/officecloud/description.json";

	/**
	 * State of a setting that is given.
	 */
	public static final String GIVEN = "given";

	/**
	 * State of a setting still to give.
	 */
	public static final String MISSING = "missing";

	/**
	 * State of a secret or file, kept in AWS, so only checked once connected.
	 */
	public static final String IN_AWS = "in_aws";

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * Component the application uses.
	 *
	 * @param name        Name in the catalogue.
	 * @param groupId     Group of its jar.
	 * @param artifactId  Artifact of its jar, which names its settings' folder.
	 * @param through     Component that brought it, by <code>group:artifact</code>,
	 *                    or <code>null</code> if the <code>pom.xml</code> names it.
	 * @param description Its description.
	 */
	public static record Used(String name, String groupId, String artifactId, String through,
			Map<String, Object> description) {

		/**
		 * Obtains the names of the components it requires.
		 *
		 * @return Names of the components it requires.
		 */
		@SuppressWarnings("unchecked")
		public List<String> requires() {
			Object requires = this.description.get("requires");
			return (requires instanceof List) ? (List<String>) requires : List.of();
		}

		/**
		 * Obtains its installer's class.
		 *
		 * @return Installer's class, if it has one.
		 */
		public Optional<String> installer() {
			Object installer = this.description.get("installer");
			return (installer instanceof String) ? Optional.of((String) installer) : Optional.empty();
		}

		/**
		 * Obtains its <code>group:artifact</code>.
		 *
		 * @return Its <code>group:artifact</code>.
		 */
		public String key() {
			return this.groupId + ":" + this.artifactId;
		}
	}

	/**
	 * Reads the description from a jar, or a folder of classes.
	 *
	 * @param jarOrFolder Jar, or folder of classes.
	 * @return Description, or <code>null</code> if it is not a component.
	 * @throws IOException If fails to read it.
	 */
	public static Map<String, Object> readDescription(Path jarOrFolder) throws IOException {
		if (Files.isDirectory(jarOrFolder)) {
			Path file = jarOrFolder.resolve(DESCRIPTION_ENTRY);
			if (!Files.isRegularFile(file)) {
				return null;
			}
			try (InputStream input = Files.newInputStream(file)) {
				return read(input);
			}
		}
		if (!Files.isRegularFile(jarOrFolder)) {
			return null;
		}
		try (ZipFile jar = new ZipFile(jarOrFolder.toFile())) {
			ZipEntry entry = jar.getEntry(DESCRIPTION_ENTRY);
			if (entry == null) {
				return null;
			}
			try (InputStream input = jar.getInputStream(entry)) {
				return read(input);
			}
		}
	}

	private static Map<String, Object> read(InputStream input) {
		return mapper.readValue(input, new TypeReference<LinkedHashMap<String, Object>>() {
		});
	}

	private final Map<String, Used> used = new LinkedHashMap<>();

	private final Path resources;

	private final ClassLoader classLoader;

	/**
	 * Settings of each file read, by its path within the resources.
	 */
	private final Map<String, TreeMap<String, String>> files = new LinkedHashMap<>();

	/**
	 * Files whose settings changed.
	 */
	private final List<String> changed = new ArrayList<>();

	/**
	 * Instantiate.
	 *
	 * @param used        Components the application uses.
	 * @param resources   Folder of the application's resources, such as
	 *                    <code>app/src/main/resources</code>.
	 * @param classLoader {@link ClassLoader} of the application, holding the
	 *                    installers.
	 */
	public ComponentPlugIns(List<Used> used, Path resources, ClassLoader classLoader) {
		for (Used component : used) {
			this.used.put(component.name(), component);
		}
		this.resources = resources;
		this.classLoader = classLoader;
	}

	/**
	 * Obtains a component the application uses.
	 *
	 * @param name Name of the component.
	 * @return {@link Used}, or <code>null</code> if not used.
	 */
	public Used getUsed(String name) {
		return this.used.get(name);
	}

	/**
	 * Obtains the names of the components the application uses.
	 *
	 * @return Names, in the order given.
	 */
	public List<String> getNames() {
		return List.copyOf(this.used.keySet());
	}

	/**
	 * Obtains the components still requiring a component.
	 *
	 * @param name     Name of the component.
	 * @param removing Names of the components being removed with it.
	 * @return Names of those requiring it.
	 */
	public List<String> requiredBy(String name, List<String> removing) {
		List<String> by = new ArrayList<>();
		for (Used component : this.used.values()) {
			if (!removing.contains(component.name()) && component.requires().contains(name)) {
				by.add(component.name());
			}
		}
		return by;
	}

	/**
	 * Obtains what removing a component removes: itself, then each component
	 * only it brought that nothing else left requires, last.
	 *
	 * @param name Name of the component.
	 * @return Names of the components removed, in order.
	 */
	public List<String> removing(String name) {
		List<String> removing = new ArrayList<>();
		removing.add(name);
		boolean more = true;
		while (more) {
			more = false;
			for (Used component : this.used.values()) {
				if (removing.contains(component.name()) || (component.through() == null)) {
					continue; // the pom.xml names it, so kept
				}
				boolean brought = removing.stream().map(this.used::get)
						.anyMatch((by) -> (by != null) && by.key().equals(component.through()));
				if (brought && this.requiredBy(component.name(), removing).isEmpty()) {
					removing.add(component.name());
					more = true;
				}
			}
		}
		return removing;
	}

	/**
	 * Obtains the installer of a component.
	 *
	 * @param name Name of the component.
	 * @return {@link ComponentInstaller}, or <code>null</code> if it has none.
	 * @throws IllegalStateException If it can not be made.
	 */
	public ComponentInstaller getInstaller(String name) throws IllegalStateException {
		Used component = this.used.get(name);
		if ((component == null) || component.installer().isEmpty()) {
			return null;
		}
		String className = component.installer().get();
		try {
			Class<?> installerClass = Class.forName(className, true, this.classLoader);
			return (ComponentInstaller) installerClass.getConstructor().newInstance();
		} catch (Exception | LinkageError ex) {
			throw new IllegalStateException(
					"Failed to make installer " + className + " of " + name + ": " + ex.getMessage(), ex);
		}
	}

	/**
	 * Installs a component, running its installer.
	 *
	 * @param name Name of the component.
	 * @throws Exception If fails to install.
	 */
	public void install(String name) throws Exception {
		ComponentInstaller installer = this.getInstaller(name);
		if (installer != null) {
			installer.install(this.installContext(name));
		}
	}

	/**
	 * Removes a component, running its remover, then deleting its own settings'
	 * file.
	 *
	 * @param name Name of the component.
	 * @throws Exception If fails to remove.
	 */
	public void remove(String name) throws Exception {
		ComponentInstaller installer = this.getInstaller(name);
		if (installer != null) {
			installer.remove(this.installContext(name));
		}
		String file = this.file(name);
		this.files.put(file, new TreeMap<>());
		if (!this.changed.contains(file)) {
			this.changed.add(file);
		}
	}

	/**
	 * Obtains the needs of a component, each with whether it is given.
	 *
	 * @param name Name of the component.
	 * @return Each need as data, with its <code>state</code>.
	 * @throws Exception If fails to obtain them.
	 */
	public List<Map<String, Object>> needs(String name) throws Exception {
		List<Map<String, Object>> needs = new ArrayList<>();
		ComponentInstaller installer = this.getInstaller(name);
		if (installer == null) {
			return needs;
		}
		for (ComponentNeed need : installer.getNeeds()) {
			Map<String, Object> data = new LinkedHashMap<>(need.toDescription());
			data.put("state",
					need.getProperty().isPresent()
							? (this.getProperty(need.getProperty().get()).isPresent() ? GIVEN : MISSING)
							: IN_AWS);
			needs.add(data);
		}
		return needs;
	}

	/**
	 * Obtains the values a component gives for elsewhere.
	 *
	 * @param name    Name of the component.
	 * @param region  Region of the application.
	 * @param address Address of the application, or <code>null</code> before
	 *                it is live.
	 * @return Each value.
	 * @throws Exception If fails to obtain them.
	 */
	public List<ComponentValue> values(String name, String region, String address) throws Exception {
		ComponentInstaller installer = this.getInstaller(name);
		if (installer == null) {
			return List.of();
		}
		return installer.getValues(new ComponentValuesContext() {

			@Override
			public Optional<String> getProperty(String property) {
				return ComponentPlugIns.this.getProperty(property);
			}

			@Override
			public String getRegion() {
				return region;
			}

			@Override
			public Optional<String> getApplicationAddress() {
				return Optional.ofNullable(address);
			}
		});
	}

	/**
	 * Sets a setting, as <code>provide</code> gives it.
	 *
	 * @param qualified Name of the setting, by the component reading it.
	 * @param value     Value.
	 */
	public void setProperty(String qualified, String value) {
		ComponentSettings.Name named = ComponentSettings.name(qualified);
		String file = this.file(named.component());
		this.settings(file).put(named.property(), value);
		if (!this.changed.contains(file)) {
			this.changed.add(file);
		}
	}

	/**
	 * Obtains a setting.
	 *
	 * @param qualified Name of the setting, by the component reading it.
	 * @return Value, if given.
	 */
	public Optional<String> getProperty(String qualified) {
		ComponentSettings.Name named = ComponentSettings.name(qualified);
		String value = this.settings(this.file(named.component())).get(named.property());
		return ((value == null) || value.isBlank()) ? Optional.empty() : Optional.of(value);
	}

	/**
	 * Saves the settings files changed, deleting any left empty, so removing a
	 * component removes its file.
	 *
	 * @return Each file changed, within the resources.
	 * @throws IOException If fails to save.
	 */
	public List<String> save() throws IOException {
		List<String> saved = new ArrayList<>(this.changed);
		for (String file : this.changed) {
			Path path = this.resources.resolve(file);
			TreeMap<String, String> settings = this.files.get(file);
			if (settings.isEmpty()) {
				if (!Files.deleteIfExists(path)) {
					saved.remove(file); // never kept, so unchanged
					continue;
				}
				Path folder = path.getParent();
				try (Stream<Path> left = Files.list(folder)) {
					if (left.findAny().isEmpty()) {
						Files.delete(folder);
					}
				} catch (IOException ex) {
					// folder kept
				}
				continue;
			}
			Properties properties = new Properties();
			properties.putAll(settings);
			StringWriter written = new StringWriter();
			properties.store(written, null);
			StringBuilder content = new StringBuilder();
			List<String> lines = new ArrayList<>(written.toString().lines().filter((line) -> !line.startsWith("#"))
					.toList());
			lines.sort(null); // the same order each time, so changes merge
			for (String line : lines) {
				content.append(line).append('\n');
			}
			Files.createDirectories(path.getParent());
			Path writing = path.resolveSibling(path.getFileName() + ".writing");
			Files.writeString(writing, content, StandardCharsets.UTF_8);
			Files.move(writing, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		}
		this.changed.clear();
		return saved;
	}

	/**
	 * Obtains the file of a component's settings.
	 */
	private String file(String component) {
		Used used = this.used.get(component);
		if (used == null) {
			throw new IllegalArgumentException(
					"No component " + component + " is in the application, so none of its settings may be given");
		}
		return ComponentSettings.file(ComponentSettings.folder(used.artifactId()), component);
	}

	/**
	 * Obtains the settings of a file, read once.
	 */
	private TreeMap<String, String> settings(String file) {
		return this.files.computeIfAbsent(file, (key) -> {
			TreeMap<String, String> settings = new TreeMap<>();
			Path path = this.resources.resolve(key);
			if (Files.isRegularFile(path)) {
				try {
					Properties properties = new Properties();
					properties.load(new StringReader(Files.readString(path, StandardCharsets.UTF_8)));
					for (String name : properties.stringPropertyNames()) {
						settings.put(name, properties.getProperty(name));
					}
				} catch (IOException ex) {
					throw new IllegalStateException("Failed to read " + key + ": " + ex.getMessage(), ex);
				}
			}
			return settings;
		});
	}

	/**
	 * Creates the {@link ComponentInstallContext} of a component.
	 */
	private ComponentInstallContext installContext(String name) {
		return new ComponentInstallContext() {

			@Override
			public String getComponentName() {
				return name;
			}

			@Override
			public Optional<String> getProperty(String property) {
				return ComponentPlugIns.this.getProperty(property);
			}

			@Override
			public void setProperty(String property, String value) {
				ComponentPlugIns.this.setProperty(property, value);
			}

			@Override
			public void removeProperty(String property) {
				ComponentSettings.Name named = ComponentSettings.name(property);
				String file = ComponentPlugIns.this.file(named.component());
				if (ComponentPlugIns.this.settings(file).remove(named.property()) != null
						&& !ComponentPlugIns.this.changed.contains(file)) {
					ComponentPlugIns.this.changed.add(file);
				}
			}
		};
	}

}
