package net.officefloor.build.maven;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * <p>
 * The catalogue of components an application can be made from, gathered from
 * the BOMs it imports.
 * <p>
 * The BOMs are walked as poms, following each BOM's imports. Only a BOM with
 * the property {@link #PROPERTY_LISTS_COMPONENTS} has its jars read, so BOMs of
 * libraries, such as the AWS SDK's, are never downloaded. Each jar with a
 * description, <code>META-INF/officecloud/description.json</code> and its
 * guide, is a component. Reading never runs a component's code.
 * <p>
 * What the application already uses is marked on each call, from its
 * dependency tree, as it changes with each component added.
 *
 * @author Daniel Sagenschneider
 */
public class Catalogue {

	/**
	 * Property of a BOM whose components describe themselves, set to
	 * <code>true</code>.
	 */
	public static final String PROPERTY_LISTS_COMPONENTS = "officecloud.catalogue";

	/**
	 * Group of the platform BOM.
	 */
	public static final String PLATFORM_GROUP_ID = "net.officefloor.build";

	/**
	 * Artifact of the platform BOM.
	 */
	public static final String PLATFORM_ARTIFACT_ID = "platform";

	/**
	 * Entry of a component's description in its jar.
	 */
	public static final String DESCRIPTION_ENTRY = "META-INF/officecloud/description.json";

	/**
	 * Folder of the guide, beside the description in the jar.
	 */
	public static final String GUIDE_FOLDER = "META-INF/officecloud/";

	/**
	 * Name of the file keeping the catalogue, in <code>target/officebuild</code>.
	 */
	public static final String FILE = "catalogue.json";

	/**
	 * Use of a component by the application.
	 */
	public static final String DIRECT = "direct", THROUGH = "through", NOT_USED = "no";

	private static final ObjectMapper mapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT)
			.build();

	/**
	 * Coordinates of an artifact.
	 */
	public static record Coordinates(String groupId, String artifactId, String version) {

		/**
		 * Obtains the key matching the artifact, whatever its version.
		 *
		 * @return <code>groupId:artifactId</code>.
		 */
		public String key() {
			return this.groupId + ":" + this.artifactId;
		}

		@Override
		public String toString() {
			return this.groupId + ":" + this.artifactId + ":" + this.version;
		}
	}

	/**
	 * A BOM, as read from its pom.
	 *
	 * @param coordinates     Its coordinates.
	 * @param listsComponents Whether it has {@link Catalogue#PROPERTY_LISTS_COMPONENTS}.
	 * @param imports         BOMs it imports.
	 * @param managed         Jars it manages itself, not those of the BOMs it
	 *                        imports.
	 */
	public static record Bom(Coordinates coordinates, boolean listsComponents, List<Coordinates> imports,
			List<Coordinates> managed) {
	}

	/**
	 * Where the BOMs and jars come from, such as Maven's repositories.
	 */
	public interface Repository {

		/**
		 * Reads a BOM.
		 *
		 * @param coordinates Its coordinates.
		 * @return {@link Bom}.
		 * @throws Exception If it can not be read.
		 */
		Bom bom(Coordinates coordinates) throws Exception;

		/**
		 * Obtains a jar, downloading it when not yet local.
		 *
		 * @param coordinates Its coordinates.
		 * @return The jar file.
		 * @throws Exception If it can not be obtained.
		 */
		Path jar(Coordinates coordinates) throws Exception;
	}

	/**
	 * An artifact the application uses.
	 *
	 * @param key     <code>groupId:artifactId</code>.
	 * @param through Key of what the application names that brought it in, or
	 *                <code>null</code> when the application names it.
	 */
	public static record Used(String key, String through) {
	}

	/**
	 * BOMs walked, each <code>groupId:artifactId:version</code>.
	 */
	private final List<String> boms;

	/**
	 * Components, each as described, with its coordinates.
	 */
	private final List<Map<String, Object>> components;

	private Catalogue(List<String> boms, List<Map<String, Object>> components) {
		this.boms = boms;
		this.components = components;
	}

	/**
	 * Gathers the catalogue, or takes the one kept when its BOMs have not
	 * changed.
	 *
	 * @param imported   BOMs the application imports.
	 * @param repository {@link Repository}.
	 * @param kept       File keeping the catalogue, or <code>null</code> to keep
	 *                   none, such as before an application exists.
	 * @return {@link Catalogue}.
	 * @throws Exception If fails to gather it.
	 */
	@SuppressWarnings("unchecked")
	public static Catalogue gather(List<Coordinates> imported, Repository repository, Path kept) throws Exception {

		// Walk the BOMs, noting those reached through the platform
		Map<String, Bom> boms = new LinkedHashMap<>();
		Map<String, Boolean> fromPlatform = new LinkedHashMap<>();
		Deque<Object[]> walk = new ArrayDeque<>();
		for (Coordinates bom : imported) {
			walk.add(new Object[] { bom, false });
		}
		while (!walk.isEmpty()) {
			Object[] next = walk.removeFirst();
			Coordinates coordinates = (Coordinates) next[0];
			boolean isPlatform = ((Boolean) next[1]) || (PLATFORM_GROUP_ID.equals(coordinates.groupId())
					&& PLATFORM_ARTIFACT_ID.equals(coordinates.artifactId()));
			String id = coordinates.toString();
			if (boms.containsKey(id)) {
				if (isPlatform && !fromPlatform.get(id)) {
					fromPlatform.put(id, true);
					for (Coordinates importing : boms.get(id).imports()) {
						walk.add(new Object[] { importing, true });
					}
				}
				continue;
			}
			Bom bom = repository.bom(coordinates);
			boms.put(id, bom);
			fromPlatform.put(id, isPlatform);
			for (Coordinates importing : bom.imports()) {
				walk.add(new Object[] { importing, isPlatform });
			}
		}
		List<String> walked = new ArrayList<>(boms.keySet());

		// Take the one kept, when its BOMs are released and unchanged
		boolean isSnapshot = walked.stream().anyMatch((bom) -> bom.endsWith("-SNAPSHOT"));
		if ((kept != null) && !isSnapshot && Files.isRegularFile(kept)) {
			try {
				Map<String, Object> read = mapper.readValue(Files.readString(kept), Map.class);
				if (walked.equals(read.get("boms"))) {
					return new Catalogue(walked, (List<Map<String, Object>>) read.get("components"));
				}
			} catch (Exception ex) {
				// Gather again
			}
		}

		// Read the description of each component
		List<Map<String, Object>> components = new ArrayList<>();
		Map<String, String> named = new LinkedHashMap<>();
		Map<String, Boolean> seen = new LinkedHashMap<>();
		for (Bom bom : boms.values()) {
			if (!bom.listsComponents()) {
				continue;
			}
			for (Coordinates managed : bom.managed()) {
				if (seen.containsKey(managed.key())) {
					continue;
				}
				seen.put(managed.key(), true);
				Map<String, Object> component = read(repository.jar(managed));
				if (component == null) {
					continue; // not a component
				}
				String name = String.valueOf(component.get("name"));
				String other = named.put(name, managed.key());
				if (other != null) {
					throw new IllegalStateException(
							"Two components are named " + name + ": " + other + " and " + managed.key());
				}
				component.put("groupId", managed.groupId());
				component.put("artifactId", managed.artifactId());
				component.put("version", managed.version());
				component.put("bom", bom.coordinates().toString());
				component.put("fromPlatform", fromPlatform.get(bom.coordinates().toString()));
				components.add(component);
			}
		}

		// Keep it
		Catalogue catalogue = new Catalogue(walked, components);
		if (kept != null) {
			Map<String, Object> keep = new LinkedHashMap<>();
			keep.put("boms", walked);
			keep.put("components", components);
			Files.createDirectories(kept.getParent());
			Files.writeString(kept, mapper.writeValueAsString(keep));
		}
		return catalogue;
	}

	/**
	 * Reads a jar's description, with its guide.
	 *
	 * @return Description, or <code>null</code> when the jar has none.
	 */
	@SuppressWarnings("unchecked")
	private static Map<String, Object> read(Path jar) throws IOException {
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			ZipEntry entry = zip.getEntry(DESCRIPTION_ENTRY);
			if (entry == null) {
				return null;
			}
			Map<String, Object> description;
			try (InputStream input = zip.getInputStream(entry)) {
				description = mapper.readValue(input, LinkedHashMap.class);
			}
			Object guide = description.get("guide");
			ZipEntry guideEntry = (guide instanceof String) ? zip.getEntry(GUIDE_FOLDER + guide) : null;
			if (guideEntry != null) {
				try (InputStream input = zip.getInputStream(guideEntry)) {
					description.put("guide", new String(input.readAllBytes(), StandardCharsets.UTF_8));
				}
			}
			return description;
		}
	}

	/**
	 * Obtains the BOMs walked.
	 *
	 * @return Each <code>groupId:artifactId:version</code>.
	 */
	public List<String> getBoms() {
		return this.boms;
	}

	/**
	 * Lists the components, each with what an AI needs to choose it, and
	 * whether the application already uses it.
	 *
	 * @param used What the application uses, or <code>null</code> before an
	 *             application exists.
	 * @return Components.
	 */
	@SuppressWarnings("unchecked")
	public List<Map<String, Object>> list(List<Used> used) {
		List<Map<String, Object>> list = new ArrayList<>();
		for (Map<String, Object> component : this.components) {
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("name", component.get("name"));
			entry.put("summary", component.get("summary"));
			entry.put("useWhen", component.get("useWhen"));
			List<Object> services = new ArrayList<>();
			for (Object service : (List<Object>) component.getOrDefault("services", List.of())) {
				services.add(((Map<String, Object>) service).get("service"));
			}
			entry.put("services", services);
			entry.put("fromPlatform", component.get("fromPlatform"));
			this.markUsed(component, entry, used);
			list.add(entry);
		}
		return list;
	}

	/**
	 * Describes one component in full: its guide, configuration and services.
	 *
	 * @param name Name of the component.
	 * @param used What the application uses, or <code>null</code>.
	 * @return Component, or <code>null</code> when none has the name.
	 */
	public Map<String, Object> describe(String name, List<Used> used) {
		for (Map<String, Object> component : this.components) {
			if (component.get("name").equals(name)) {
				Map<String, Object> entry = new LinkedHashMap<>(component);
				this.markUsed(component, entry, used);
				return entry;
			}
		}
		return null;
	}

	/**
	 * Obtains the names of the components.
	 *
	 * @return Names.
	 */
	public List<String> getNames() {
		return this.components.stream().map((component) -> String.valueOf(component.get("name"))).toList();
	}

	/**
	 * Marks whether the application uses the component.
	 */
	private void markUsed(Map<String, Object> component, Map<String, Object> entry, List<Used> used) {
		if (used == null) {
			return;
		}
		String key = component.get("groupId") + ":" + component.get("artifactId");
		Used found = used.stream().filter((use) -> use.key().equals(key)).findFirst().orElse(null);
		if (found == null) {
			entry.put("used", NOT_USED);
		} else if (found.through() == null) {
			entry.put("used", DIRECT);
		} else {
			entry.put("used", THROUGH);
			String through = found.through();
			for (Map<String, Object> other : this.components) {
				if (through.equals(other.get("groupId") + ":" + other.get("artifactId"))) {
					through = String.valueOf(other.get("name"));
				}
			}
			entry.put("through", through);
		}
	}

}
