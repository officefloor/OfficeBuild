package net.officefloor.build.maven;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

/**
 * <p>
 * Adds a component of the catalogue to the application, as a dependency in its
 * <code>pom.xml</code>, without a version as its BOM manages it. The rest of
 * the file is kept as it is.
 * <p>
 * Adding it to the code, such as in <code>Application.java</code>, is done as
 * its guide says.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_CATALOGUE</code>
 * followed by its JSON: <code>added</code> or <code>already_added</code>, with
 * the component's <code>name</code>, and <code>plugIn</code> when it has an
 * installer or requires other components, so is then installed with
 * <code>officebuild:install</code>, or a failure, <code>not_found</code>,
 * <code>not_gathered</code> or <code>not_added</code>, with its
 * <code>message</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "add", threadSafe = false)
public class AddMojo extends AbstractCatalogueMojo {

	/**
	 * Status once added.
	 */
	public static final String ADDED = "added";

	/**
	 * Status when the <code>pom.xml</code> already names it.
	 */
	public static final String ALREADY_ADDED = "already_added";

	/**
	 * Status when the <code>pom.xml</code> could not be changed.
	 */
	public static final String NOT_ADDED = "not_added";

	/**
	 * Name of the component to add.
	 */
	@Parameter(property = "officebuild.name", required = true)
	String name;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Catalogue catalogue = this.gather();
		Map<String, Object> component = catalogue.describe(this.name.trim(), null);
		if (component == null) {
			throw this.fail(NOT_FOUND,
					"No component is named " + this.name + ". The components are " + catalogue.getNames());
		}
		String groupId = String.valueOf(component.get("groupId"));
		String artifactId = String.valueOf(component.get("artifactId"));
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("name", component.get("name"));
		answer.put("plugIn", component.containsKey("installer")
				|| !((java.util.List<?>) component.getOrDefault("requires", java.util.List.of())).isEmpty());
		answer.put("pom", this.project.getBasedir().toPath().getParent()
				.relativize(this.project.getFile().toPath()).toString());
		try {
			Path pom = this.project.getFile().toPath();
			String added = add(Files.readString(pom, StandardCharsets.UTF_8), groupId, artifactId);
			if (added == null) {
				this.answer(ALREADY_ADDED, answer);
				return;
			}
			Files.writeString(pom, added, StandardCharsets.UTF_8);
		} catch (Exception ex) {
			throw this.fail(NOT_ADDED, "Failed to add " + this.name + " to pom.xml: " + ex.getMessage());
		}
		this.answer(ADDED, answer);
	}

	private static final Pattern INDENT = Pattern.compile("(?m)^([ \\t]+)<modelVersion>");

	/**
	 * Adds a dependency to a <code>pom.xml</code>, keeping the rest of it as it
	 * is.
	 *
	 * @param pom        Content of the <code>pom.xml</code>.
	 * @param groupId    Group of the dependency.
	 * @param artifactId Artifact of the dependency.
	 * @return The new content, or <code>null</code> when it already names the
	 *         dependency.
	 * @throws Exception If it can not be added.
	 */
	public static String add(String pom, String groupId, String artifactId) throws Exception {
		Model model = new MavenXpp3Reader().read(new StringReader(pom));
		if (model.getDependencies().stream()
				.anyMatch((dependency) -> groupId.equals(dependency.getGroupId())
						&& artifactId.equals(dependency.getArtifactId()))) {
			return null;
		}

		// Indent as the file does
		Matcher indentMatcher = INDENT.matcher(pom);
		String indent = indentMatcher.find() ? indentMatcher.group(1) : "\t";
		String newline = pom.contains("\r\n") ? "\r\n" : "\n";
		String dependency = indent + indent + "<dependency>" + newline //
				+ indent + indent + indent + "<groupId>" + groupId + "</groupId>" + newline //
				+ indent + indent + indent + "<artifactId>" + artifactId + "</artifactId>" + newline //
				+ indent + indent + "</dependency>" + newline;

		// Last of the project's own dependencies, never those of a plugin
		String added;
		Matcher end = Pattern.compile("(?m)^" + Pattern.quote(indent) + "</dependencies>").matcher(pom);
		if (end.find()) {
			added = pom.substring(0, end.start()) + dependency + pom.substring(end.start());
		} else {
			String dependencies = indent + "<dependencies>" + newline + dependency + indent + "</dependencies>"
					+ newline;
			Matcher before = Pattern.compile("(?m)^(" + Pattern.quote(indent) + "<build>|</project>)").matcher(pom);
			if (!before.find()) {
				throw new IllegalStateException("pom.xml has no </project>");
			}
			added = pom.substring(0, before.start()) + dependencies + pom.substring(before.start());
		}

		// Only ever writes a pom.xml naming it
		Model check = new MavenXpp3Reader().read(new StringReader(added));
		if (check.getDependencies().stream().noneMatch(
				(named) -> groupId.equals(named.getGroupId()) && artifactId.equals(named.getArtifactId()))) {
			throw new IllegalStateException("pom.xml is laid out in a way that can not be changed safely");
		}
		return added;
	}

}
