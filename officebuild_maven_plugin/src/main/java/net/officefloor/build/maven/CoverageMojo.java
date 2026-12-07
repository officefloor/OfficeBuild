package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;

import net.officefloor.build.quality.BackEndCoverage;
import net.officefloor.build.quality.ChangedLines;
import net.officefloor.build.quality.CoverageFigure;
import net.officefloor.build.quality.WebQuality;
import net.officefloor.build.run.Coverage;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Works out how many of the lines changed since a commit the tests ran, for
 * the back end and the front end each.
 * <p>
 * The tests are run first, measured, with the environment variable
 * {@link Coverage#FOLDER} naming the folder this reads, by default
 * <code>target/officebuild/coverage</code> of the folder the build starts in.
 * Only lines holding code are counted. A changed line the tests never loaded
 * counts as not run.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_COVERAGE</code> followed
 * by its JSON: <code>measured</code> with <code>backEnd</code> and
 * <code>frontEnd</code>, each giving its <code>lines</code> and those
 * <code>covered</code>, or <code>not_measured</code> with its
 * <code>message</code>. It never fails the build, as coverage is only recorded.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "coverage", aggregator = true, threadSafe = true)
public class CoverageMojo extends AbstractMojo {

	/**
	 * Start of the answer's line.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_COVERAGE ";

	/**
	 * Folder of the measures, within the folder the build starts in.
	 */
	public static final String MEASURES = "target/officebuild/coverage";

	/**
	 * Commit the lines changed since are counted.
	 */
	@Parameter(property = "officebuild.since", required = true)
	String since;

	@Parameter(defaultValue = "${session}", readonly = true)
	MavenSession session;

	/**
	 * Folder the build was started in.
	 */
	@Parameter(defaultValue = "${session.executionRootDirectory}", readonly = true)
	File root;

	/**
	 * Front end's checker, or <code>null</code> to install it, for tests.
	 */
	WebQuality webQuality;

	/**
	 * Projects to measure, or <code>null</code> for the session's, for tests.
	 */
	List<MavenProject> projects;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Path from = this.root.toPath().toAbsolutePath().normalize();
		Path measures = Coverage.folder();
		if (measures == null) {
			measures = from.resolve(MEASURES);
		}
		Map<String, Object> answer = new LinkedHashMap<>();
		try {
			Map<String, Set<Integer>> changed = ChangedLines.since(from, this.since);
			Map<String, Map<Integer, Boolean>> backEnd = new TreeMap<>();
			Map<String, Map<Integer, Boolean>> frontEnd = new TreeMap<>();
			List<MavenProject> measuring = (this.projects != null) ? this.projects : this.session.getProjects();
			for (MavenProject project : measuring) {
				Path base = project.getBasedir().toPath();
				Path built = Path.of(project.getBuild().getDirectory()).toAbsolutePath();
				List<Path> sources = project.getCompileSourceRoots().stream().map(Path::of).map(Path::toAbsolutePath)
						.filter((source) -> !source.startsWith(built)).toList();
				backEnd.putAll(BackEndCoverage.measure(from, measures.resolve(Coverage.BACK_END_FILE),
						Path.of(project.getBuild().getOutputDirectory()), sources));
				if (Files.isRegularFile(base.resolve(QualityMojo.PACKAGE))) {
					WebQuality web = (this.webQuality != null) ? this.webQuality
							: WebQuality.install(Path.of(System.getProperty("user.home")), WebQuality.PROCESSES,
									getLog()::info);
					frontEnd.putAll(web.coverage(from, base, measures));
				}
			}
			CoverageFigure backEndFigure = CoverageFigure.of(backEnd, changed);
			CoverageFigure frontEndFigure = CoverageFigure.of(frontEnd, changed);
			answer.put("status", "measured");
			answer.put("backEnd", figure(backEndFigure));
			answer.put("frontEnd", figure(frontEndFigure));
			getLog().info("The tests ran " + backEndFigure.covered() + " of " + backEndFigure.lines()
					+ " changed lines of the back end, and " + frontEndFigure.covered() + " of "
					+ frontEndFigure.lines() + " of the front end");
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			answer.clear();
			answer.put("status", "not_measured");
			answer.put("message", "Interrupted");
		} catch (Exception ex) {
			answer.clear();
			answer.put("status", "not_measured");
			answer.put("message", "What the tests ran could not be worked out: " + ex.getMessage());
		}
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
	}

	private static Map<String, Object> figure(CoverageFigure figure) {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("lines", figure.lines());
		answer.put("covered", figure.covered());
		return answer;
	}

}
