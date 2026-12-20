package net.officefloor.build.maven;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * Removes a component from the application: runs its remover, then that of each
 * component only it brought that nothing else requires, deletes each one's own
 * settings file, and takes its dependency out of the <code>pom.xml</code>.
 *
 * Answers <code>removed</code>, with the components removed, or
 * <code>required_by</code>, naming those still requiring it, with nothing
 * changed.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "remove", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class RemoveMojo extends AbstractComponentMojo {

	/**
	 * Status once removed.
	 */
	public static final String REMOVED = "removed";

	/**
	 * Status when another component still requires it.
	 */
	public static final String REQUIRED_BY = "required_by";

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		List<String> by = plugIns.requiredBy(component, List.of(component));
		if (!by.isEmpty()) {
			answer.put("by", by);
			return REQUIRED_BY;
		}
		ComponentPlugIns.Used used = plugIns.getUsed(component);
		Path pom = this.pom();
		String removedPom = (used.through() == null)
				? remove(Files.readString(pom, StandardCharsets.UTF_8), used.groupId(), used.artifactId())
				: null;
		if ((used.through() != null) || (removedPom == null)) {
			answer.put("by", List.of(used.through() != null ? used.through() : "pom.xml"));
			answer.put("message", "It was added through another component, so is removed with it");
			return REQUIRED_BY;
		}
		List<String> removing = plugIns.removing(component);
		for (String removed : removing) {
			plugIns.remove(removed);
		}
		answer.put("removed", removing);
		answer.put("settings", plugIns.save());
		Files.writeString(pom, removedPom, StandardCharsets.UTF_8);
		return REMOVED;
	}

	private static final Pattern DEPENDENCY = Pattern
			.compile("(?s)\\r?\\n[ \\t]*<dependency>(?:(?!</dependency>).)*</dependency>[ \\t]*(?=\\r?\\n)");

	/**
	 * Takes a dependency out of a <code>pom.xml</code>, keeping the rest of it as
	 * it is.
	 *
	 * @param pom        Content of the <code>pom.xml</code>.
	 * @param groupId    Group of the dependency.
	 * @param artifactId Artifact of the dependency.
	 * @return The new content, or <code>null</code> when the project's own
	 *         dependencies do not name it.
	 * @throws Exception If it can not be read.
	 */
	public static String remove(String pom, String groupId, String artifactId) throws Exception {
		Model model = new MavenXpp3Reader().read(new StringReader(pom));
		if (model.getDependencies().stream().noneMatch(
				(dependency) -> groupId.equals(dependency.getGroupId()) && artifactId.equals(dependency.getArtifactId()))) {
			return null;
		}
		Matcher matcher = DEPENDENCY.matcher(pom);
		while (matcher.find()) {
			String block = matcher.group();
			if (!block.matches("(?s).*<groupId>\\s*" + Pattern.quote(groupId) + "\\s*</groupId>.*")
					|| !block.matches("(?s).*<artifactId>\\s*" + Pattern.quote(artifactId) + "\\s*</artifactId>.*")) {
				continue;
			}
			String removed = pom.substring(0, matcher.start()) + pom.substring(matcher.end());

			// Only this dependency of the project's own taken out, nothing else
			Model check = new MavenXpp3Reader().read(new StringReader(removed));
			if ((check.getDependencies().size() == model.getDependencies().size() - 1)
					&& check.getDependencies().stream()
							.noneMatch((named) -> groupId.equals(named.getGroupId())
									&& artifactId.equals(named.getArtifactId()))
					&& count(check) == count(model) - 1) {
				return removed;
			}
		}
		throw new IllegalStateException("pom.xml is laid out in a way that can not be changed safely");
	}

	/**
	 * Counts every dependency of a model, of the project, its management and
	 * plugins.
	 */
	private static int count(Model model) {
		int count = model.getDependencies().size();
		if (model.getDependencyManagement() != null) {
			count += model.getDependencyManagement().getDependencies().size();
		}
		if (model.getBuild() != null) {
			count += model.getBuild().getPlugins().stream().mapToInt((plugin) -> plugin.getDependencies().size())
					.sum();
		}
		return count;
	}

}
