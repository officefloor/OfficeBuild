package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.Model;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Component;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.project.ProjectBuildingRequest;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.resolution.ArtifactRequest;

import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Gathers the {@link Catalogue} through Maven, with the application's own
 * repositories, and reads what the application uses from its dependency tree.
 * <p>
 * The answer is written as one line, {@link #ANSWER_LINE} followed by its JSON,
 * with its <code>status</code>.
 *
 * @author Daniel Sagenschneider
 */
public abstract class AbstractCatalogueMojo extends AbstractMojo {

	/**
	 * Start of the answer's line.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_CATALOGUE ";

	/**
	 * Status when the catalogue could not be gathered.
	 */
	public static final String NOT_GATHERED = "not_gathered";

	/**
	 * Status when no component has the name.
	 */
	public static final String NOT_FOUND = "not_found";

	/**
	 * Scopes the application runs with.
	 */
	private static final Set<String> RUN_SCOPES = Set.of(Artifact.SCOPE_COMPILE, Artifact.SCOPE_RUNTIME,
			Artifact.SCOPE_SYSTEM, Artifact.SCOPE_PROVIDED);

	private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([^}]+)\\}");

	private static final ObjectMapper mapper = new ObjectMapper();

	@Parameter(defaultValue = "${session}", readonly = true)
	MavenSession session;

	@Parameter(defaultValue = "${project}", readonly = true)
	MavenProject project;

	/**
	 * Version of this plugin, the platform's, for the catalogue before an
	 * application exists.
	 */
	@Parameter(defaultValue = "${plugin.version}", readonly = true)
	String pluginVersion;

	@Component
	ProjectBuilder projectBuilder;

	@Component
	RepositorySystem repositorySystem;

	/**
	 * Indicates whether there is an application, rather than Maven run in a
	 * folder without one.
	 *
	 * @return <code>true</code> if there is an application.
	 */
	protected boolean isApplication() {
		return (this.project != null) && (this.project.getFile() != null);
	}

	/**
	 * Gathers the catalogue of the application's BOMs, or of the platform at this
	 * plugin's version before an application exists.
	 *
	 * @return {@link Catalogue}.
	 * @throws MojoFailureException If fails to gather it, having written the
	 *                              answer.
	 */
	protected Catalogue gather() throws MojoFailureException {
		try {
			List<Catalogue.Coordinates> imported = new ArrayList<>();
			Path kept = null;
			if (this.isApplication()) {
				for (MavenProject from = this.project; from != null; from = from.getParent()) {
					imported.addAll(imports(from.getOriginalModel(), from));
				}
				kept = Path.of(this.project.getBuild().getDirectory()).resolve("officebuild").resolve(Catalogue.FILE);
			} else {
				imported.add(new Catalogue.Coordinates(Catalogue.PLATFORM_GROUP_ID, Catalogue.PLATFORM_ARTIFACT_ID,
						this.pluginVersion));
			}
			return Catalogue.gather(imported, new MavenRepository(), kept);
		} catch (Exception ex) {
			throw this.fail(NOT_GATHERED, "Failed to gather the components: " + ex.getMessage());
		}
	}

	/**
	 * Obtains what the application uses, from its dependency tree.
	 *
	 * @return What it uses, or <code>null</code> before an application exists.
	 */
	protected List<Catalogue.Used> used() {
		if (!this.isApplication()) {
			return null;
		}
		List<Catalogue.Used> used = new ArrayList<>();
		for (Artifact artifact : this.project.getArtifacts()) {
			if (!RUN_SCOPES.contains(artifact.getScope())) {
				continue; // only in tests
			}
			List<String> trail = artifact.getDependencyTrail();
			String through = null;
			if ((trail != null) && (trail.size() > 2)) {
				String[] named = trail.get(1).split(":");
				through = named[0] + ":" + named[1];
			}
			used.add(new Catalogue.Used(artifact.getGroupId() + ":" + artifact.getArtifactId(), through));
		}
		return used;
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
		this.answer(status, Map.of("message", message));
		return new MojoFailureException(message);
	}

	/**
	 * Obtains the BOMs a pom imports itself, its expressions filled in.
	 */
	private static List<Catalogue.Coordinates> imports(Model original, MavenProject effective) {
		List<Catalogue.Coordinates> imports = new ArrayList<>();
		DependencyManagement management = (original != null) ? original.getDependencyManagement() : null;
		if (management == null) {
			return imports;
		}
		for (Dependency dependency : management.getDependencies()) {
			if ("import".equals(dependency.getScope()) && "pom".equals(dependency.getType())) {
				imports.add(new Catalogue.Coordinates(fill(dependency.getGroupId(), effective),
						fill(dependency.getArtifactId(), effective), fill(dependency.getVersion(), effective)));
			}
		}
		return imports;
	}

	/**
	 * Fills in a pom's expressions, such as <code>${officebuild-version}</code>.
	 */
	private static String fill(String value, MavenProject project) {
		Properties properties = project.getProperties();
		for (int i = 0; (value != null) && value.contains("${") && (i < 10); i++) {
			Matcher matcher = EXPRESSION.matcher(value);
			StringBuilder filled = new StringBuilder();
			while (matcher.find()) {
				String name = matcher.group(1);
				String replacement = switch (name) {
				case "project.version", "version", "pom.version" -> project.getVersion();
				case "project.groupId", "groupId", "pom.groupId" -> project.getGroupId();
				case "project.parent.version" -> project.getParent() != null ? project.getParent().getVersion() : null;
				default -> properties.getProperty(name);
				};
				matcher.appendReplacement(filled,
						Matcher.quoteReplacement(replacement != null ? replacement : matcher.group()));
			}
			matcher.appendTail(filled);
			if (filled.toString().equals(value)) {
				break;
			}
			value = filled.toString();
		}
		return value;
	}

	/**
	 * {@link Catalogue.Repository} of Maven, with the application's repositories.
	 */
	private class MavenRepository implements Catalogue.Repository {

		private final Map<String, MavenProject> built = new HashMap<>();

		private MavenProject build(Catalogue.Coordinates coordinates) throws Exception {
			MavenProject bom = this.built.get(coordinates.toString());
			if (bom == null) {
				ProjectBuildingRequest request = new DefaultProjectBuildingRequest(
						AbstractCatalogueMojo.this.session.getProjectBuildingRequest());
				request.setProcessPlugins(false);
				request.setResolveDependencies(false);
				request.setValidationLevel(ModelBuildingRequest.VALIDATION_LEVEL_MINIMAL);
				request.setProject(null);
				if (AbstractCatalogueMojo.this.project != null) {
					request.setRemoteRepositories(AbstractCatalogueMojo.this.project.getRemoteArtifactRepositories());
				}
				Artifact pom = new DefaultArtifact(coordinates.groupId(), coordinates.artifactId(),
						coordinates.version(), null, "pom", null, new DefaultArtifactHandler("pom"));
				bom = AbstractCatalogueMojo.this.projectBuilder.build(pom, request).getProject();
				this.built.put(coordinates.toString(), bom);
			}
			return bom;
		}

		private static List<Dependency> managed(MavenProject project) {
			DependencyManagement management = project.getDependencyManagement();
			return (management != null) ? management.getDependencies() : List.of();
		}

		@Override
		public Catalogue.Bom bom(Catalogue.Coordinates coordinates) throws Exception {
			MavenProject bom = this.build(coordinates);
			List<Catalogue.Coordinates> imports = imports(bom.getOriginalModel(), bom);
			boolean listsComponents = Boolean.parseBoolean(
					bom.getProperties().getProperty(Catalogue.PROPERTY_LISTS_COMPONENTS, "false"));

			// Its own jars, as Maven puts what it imports into its own
			List<Catalogue.Coordinates> own = new ArrayList<>();
			if (listsComponents) {
				Set<String> imported = new HashSet<>();
				for (Catalogue.Coordinates importing : imports) {
					for (Dependency dependency : managed(this.build(importing))) {
						imported.add(dependency.getManagementKey());
					}
				}
				for (Dependency dependency : managed(bom)) {
					if ("jar".equals(dependency.getType()) && (dependency.getClassifier() == null)
							&& !imported.contains(dependency.getManagementKey())) {
						own.add(new Catalogue.Coordinates(dependency.getGroupId(), dependency.getArtifactId(),
								dependency.getVersion()));
					}
				}
			}
			return new Catalogue.Bom(coordinates, listsComponents, imports, own);
		}

		@Override
		public Path jar(Catalogue.Coordinates coordinates) throws Exception {
			ArtifactRequest request = new ArtifactRequest(
					new org.eclipse.aether.artifact.DefaultArtifact(coordinates.groupId(), coordinates.artifactId(),
							"jar", coordinates.version()),
					(AbstractCatalogueMojo.this.project != null)
							? AbstractCatalogueMojo.this.project.getRemoteProjectRepositories()
							: List.of(),
					null);
			File file = AbstractCatalogueMojo.this.repositorySystem
					.resolveArtifact(AbstractCatalogueMojo.this.session.getRepositorySession(), request).getArtifact()
					.getFile();
			return file.toPath();
		}
	}

}
