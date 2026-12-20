package net.officefloor.build.maven;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

import tools.jackson.databind.ObjectMapper;

/**
 * Goal running the plug in of a component the application uses, in the
 * application's own build, as only adding a component trusts its code.
 *
 * @author Daniel Sagenschneider
 */
public abstract class AbstractComponentMojo extends AbstractMojo {

	/**
	 * Start of the answer's line.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_COMPONENT ";

	/**
	 * Status when the application does not use the component.
	 */
	public static final String NOT_ADDED = "not_added";

	/**
	 * Status when its plug in failed.
	 */
	public static final String FAILED = "failed";

	/**
	 * Scopes the application runs with.
	 */
	private static final Set<String> RUN_SCOPES = Set.of(Artifact.SCOPE_COMPILE, Artifact.SCOPE_RUNTIME,
			Artifact.SCOPE_SYSTEM, Artifact.SCOPE_PROVIDED);

	private static final ObjectMapper mapper = new ObjectMapper();

	@Parameter(defaultValue = "${project}", readonly = true)
	MavenProject project;

	/**
	 * Name of the component.
	 */
	@Parameter(property = "officebuild.name")
	String name;

	/**
	 * Folder of the application's resources, holding each component's settings.
	 */
	@Parameter(defaultValue = "${project.basedir}/src/main/resources", readonly = true)
	File resourcesDirectory;

	/**
	 * Class path of the application, holding the installers.
	 */
	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

	/**
	 * Components the application uses. Given in tests, otherwise from the
	 * project's dependencies.
	 */
	List<ComponentPlugIns.Used> used;

	/**
	 * <code>pom.xml</code> of the application. Given in tests, otherwise the
	 * project's.
	 */
	Path pomFile;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		String component = (this.name == null) ? "" : this.name.trim();
		if (component.isEmpty() && this.isNameRequired()) {
			throw this.fail(NOT_ADDED, "Name the component with -Dofficebuild.name");
		}
		try (URLClassLoader loader = DeployMojo.applicationClassLoader(this.classpathElements)) {
			ComponentPlugIns plugIns = new ComponentPlugIns(this.used(), this.resourcesDirectory.toPath(), loader);
			if (!component.isEmpty() && (plugIns.getUsed(component) == null)) {
				throw this.fail(NOT_ADDED,
						"The application does not use " + component + ". Add it with add_component first");
			}
			Map<String, Object> answer = new LinkedHashMap<>();
			if (!component.isEmpty()) {
				answer.put("name", component);
			}
			String status = this.run(component, plugIns, answer);
			this.answer(status, answer);
		} catch (MojoFailureException ex) {
			throw ex;
		} catch (Exception ex) {
			throw this.fail(FAILED, "The plug in of " + component + " failed: " + ex.getMessage());
		}
	}

	/**
	 * Indicates whether the goal is of one component, so needs its name.
	 *
	 * @return <code>true</code> when the name is needed.
	 */
	protected boolean isNameRequired() {
		return true;
	}

	/**
	 * Runs the goal on the component.
	 *
	 * @param component Name of the component, which the application uses.
	 * @param plugIns   {@link ComponentPlugIns}.
	 * @param answer    Answer to fill in.
	 * @return Status.
	 * @throws Exception If fails.
	 */
	protected abstract String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer)
			throws Exception;

	/**
	 * Obtains the components the application uses, each a jar of its run time
	 * class path describing itself.
	 */
	private List<ComponentPlugIns.Used> used() throws Exception {
		if (this.used != null) {
			return this.used;
		}
		List<ComponentPlugIns.Used> used = new ArrayList<>();
		for (Artifact artifact : this.project.getArtifacts()) {
			if (!RUN_SCOPES.contains(artifact.getScope()) || (artifact.getFile() == null)) {
				continue;
			}
			Map<String, Object> description = ComponentPlugIns.readDescription(artifact.getFile().toPath());
			if (description == null) {
				continue; // not a component
			}
			List<String> trail = artifact.getDependencyTrail();
			String through = null;
			if ((trail != null) && (trail.size() > 2)) {
				String[] named = trail.get(1).split(":");
				through = named[0] + ":" + named[1];
			}
			used.add(new ComponentPlugIns.Used(String.valueOf(description.get("name")), artifact.getGroupId(),
					artifact.getArtifactId(), through, description));
		}
		return used;
	}

	/**
	 * Obtains the <code>pom.xml</code> of the application.
	 *
	 * @return <code>pom.xml</code>.
	 */
	protected Path pom() {
		return (this.pomFile != null) ? this.pomFile : this.project.getFile().toPath();
	}

	/**
	 * Writes the answer's line.
	 *
	 * @param status Status.
	 * @param answer Further details.
	 */
	protected void answer(String status, Map<String, Object> answer) {
		Map<String, Object> line = new LinkedHashMap<>();
		line.put("status", status);
		line.putAll(answer);
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(line));
	}

	/**
	 * Writes the failure's line.
	 *
	 * @param status  Status.
	 * @param message What is wrong, in plain words.
	 * @return {@link MojoFailureException} to throw.
	 */
	protected MojoFailureException fail(String status, String message) {
		Map<String, Object> answer = new LinkedHashMap<>();
		if ((this.name != null) && !this.name.isBlank()) {
			answer.put("name", this.name.trim());
		}
		answer.put("message", message);
		this.answer(status, answer);
		return new MojoFailureException(message);
	}

}
