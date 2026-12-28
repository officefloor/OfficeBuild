package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import net.officefloor.build.quality.JavaQuality;
import net.officefloor.build.quality.Problem;
import net.officefloor.build.quality.WebQuality;

/**
 * <p>
 * Checks the quality of a module's code: its Java with PMD, and, when it holds
 * a <code>package.json</code>, its front end, formatted with Prettier then
 * checked with ESLint, and, when it holds database migrations in
 * <code>src/main/resources/db/migration</code>, that they hold only what Aurora
 * DSQL accepts, with AWS's dsql-lint.
 * <p>
 * The rules are OfficeBuild's, never the application's, so it has no settings
 * and can not be skipped. Each problem is written as an error, with its file,
 * line and rule, and any fails the build.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "quality", threadSafe = true, requiresDependencyResolution = ResolutionScope.COMPILE)
public class QualityMojo extends AbstractMojo {

	/**
	 * Front end's description, which makes a module a front end.
	 */
	public static final String PACKAGE = "package.json";

	/**
	 * Folder of the database's migrations, which Flyway runs.
	 */
	public static final String MIGRATIONS = "src/main/resources/db/migration";

	@Parameter(defaultValue = "${project}", readonly = true)
	MavenProject project;

	/**
	 * Folder the build was started in, which the problems' files are relative
	 * to.
	 */
	@Parameter(defaultValue = "${session.executionRootDirectory}", readonly = true)
	File root;

	/**
	 * Java version of the code.
	 */
	@Parameter(defaultValue = "${maven.compiler.release}", readonly = true)
	String javaVersion;

	/**
	 * Front end's checker, or <code>null</code> to install it, for tests.
	 */
	WebQuality webQuality;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Path base = this.project.getBasedir().toPath();
		Path from = (this.root != null) ? this.root.toPath() : base;
		List<Problem> problems = new ArrayList<>();
		int more = 0;
		try {
			// The back end's own code, not what the build generates
			Path built = Path.of(this.project.getBuild().getDirectory()).toAbsolutePath();
			List<Path> sources = this.project.getCompileSourceRoots().stream().map(Path::of)
					.map(Path::toAbsolutePath).filter((source) -> !source.startsWith(built)).toList();
			List<Path> classpath = this.project.getCompileClasspathElements().stream().map(Path::of).toList();
			if (sources.stream().anyMatch(Files::isDirectory)) {
				getLog().info("Checking the quality of the back end's code");
				problems.addAll(JavaQuality.check(from, sources, classpath, this.javaVersion));
			}

			// The front end
			WebQuality web = null;
			if (Files.isRegularFile(base.resolve(PACKAGE))) {
				web = this.web();
				getLog().info("Formatting and checking the quality of the front end's code");
				WebQuality.Answer answer = web.check(from, base);
				for (String formatted : answer.formatted()) {
					getLog().info("Formatted " + formatted);
				}
				problems.addAll(answer.problems());
				more += answer.more();
			}

			// The database's migrations
			Path migrations = base.resolve(MIGRATIONS);
			if (Files.isDirectory(migrations)) {
				web = (web != null) ? web : this.web();
				getLog().info("Checking the database's migrations hold only what Aurora DSQL accepts");
				WebQuality.Answer answer = web.migrations(from, migrations);
				problems.addAll(answer.problems());
				more += answer.more();
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new MojoExecutionException("Interrupted checking the quality of the code", ex);
		} catch (Exception ex) {
			throw new MojoExecutionException("The quality of the code could not be checked: " + ex.getMessage(), ex);
		}

		if (problems.isEmpty()) {
			getLog().info("The quality of the code passed");
			return;
		}
		for (Problem problem : problems) {
			getLog().error(problem.toString());
		}
		if (more > 0) {
			getLog().error("And " + more + " more problems");
		}
		throw new MojoFailureException(
				"The quality of the code did not pass, with " + (problems.size() + more) + " problems to fix");
	}

	/**
	 * Obtains the checker, installing it if not yet installed.
	 *
	 * @return {@link WebQuality}.
	 * @throws Exception If fails to install it.
	 */
	private WebQuality web() throws Exception {
		return (this.webQuality != null) ? this.webQuality
				: WebQuality.install(Path.of(System.getProperty("user.home")), WebQuality.PROCESSES, getLog()::info);
	}

}
