package net.officefloor.build.maven;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import net.officefloor.cloud.database.DatabaseMigration;
import net.officefloor.cloud.database.MigrationException;
import net.officefloor.cloud.database.Migrations;
import net.officefloor.cloud.database.SchemaPath;
import net.officefloor.cloud.database.local.LocalDatabase;

/**
 * <p>
 * Checks a release's migrations can be applied while the code that is live
 * keeps running, as {@link SchemaPath} does, on the PostgreSQL standing in for
 * DSQL. Run it in the project of the code that is live, such as a worktree of
 * the commit that last went live, so its class path holds the live code's
 * entities and the migrations it went live with. The release's migrations are
 * read from their folder.
 * <p>
 * Answers one line, <code>OFFICEBUILD_SCHEMA</code> then JSON, with a fixed
 * status: <code>checked</code>, with the <code>path</code> of migrations
 * applied after the start, or <code>migration_changed</code>,
 * <code>migration_missing</code>, <code>migration_out_of_order</code>,
 * <code>migration_refused</code>, <code>schema_cleaned_too_soon</code> or
 * <code>schema_path_differs</code>, each with its <code>message</code> and the
 * <code>migration</code> when known. <code>not_checked</code> when it could
 * not be checked.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "schema", threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class SchemaMojo extends AbstractMojo {

	/**
	 * Start of the line answering the check.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_SCHEMA ";

	/**
	 * Port of the database used only for the check, apart from those of running
	 * locally and of the tests.
	 */
	public static final int DATABASE_PORT = 5697;

	/**
	 * Longest to wait for the database to start.
	 */
	static final Duration START_TIMEOUT = Duration.ofSeconds(60);

	/**
	 * Folder of the release's migrations.
	 */
	@Parameter(property = "officebuild.releaseMigrations", required = true)
	File releaseMigrations;

	/**
	 * File of the migrations applied to the database that is live, as
	 * <code>officebuild:history</code> answers them: <code>applied</code>, each
	 * with its <code>version</code>, <code>script</code> and
	 * <code>checksum</code>. A checksum not given is not checked. None applied
	 * beyond the live code's when not given.
	 */
	@Parameter(property = "officebuild.history")
	File history;

	/**
	 * Port of the database used only for the check.
	 */
	@Parameter(property = "officebuild.databasePort")
	Integer databasePort;

	/**
	 * Class path of this project when running: its classes and libraries.
	 */
	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Map<String, Object> answer = new LinkedHashMap<>();
		try (URLClassLoader liveCode = DeployMojo.applicationClassLoader(this.classpathElements)) {
			Migrations live = Migrations.read(liveCode);
			Migrations release = read(this.releaseMigrations.toPath());
			List<DatabaseMigration.History> applied = applied(this.history);
			int port = (this.databasePort != null) ? this.databasePort : DATABASE_PORT;
			LocalDatabase database = LocalDatabase.ensureRunning(LocalDatabase.getConfiguredMode(), port,
					START_TIMEOUT, getLog()::info);
			List<String> path;
			Thread thread = Thread.currentThread();
			ClassLoader previous = thread.getContextClassLoader();
			try {
				thread.setContextClassLoader(liveCode);
				path = SchemaPath.check(database.getDataSource(), database::clear, live, applied, release, liveCode,
						getLog()::info);
			} finally {
				thread.setContextClassLoader(previous);
			}
			answer.put("status", "checked");
			answer.put("path", path);
		} catch (MigrationException ex) {
			answer.put("status", ex.getReason().getStatus());
			answer.put("message", ex.getMessage());
			if (ex.getMigration() != null) {
				answer.put("migration", ex.getMigration());
			}
		} catch (Exception ex) {
			answer.put("status", "not_checked");
			answer.put("message", "The migrations could not be checked: " + ex.getMessage());
		}
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		if (!"checked".equals(answer.get("status"))) {
			throw new MojoFailureException(String.valueOf(answer.get("message")));
		}
	}

	/**
	 * Reads the release's migrations from their folder, none if it has none.
	 */
	static Migrations read(Path folder) throws Exception {
		if (!Files.isDirectory(folder)) {
			return Migrations.NONE;
		}
		Map<String, Object> scripts = new TreeMap<>();
		try (Stream<Path> files = Files.list(folder)) {
			for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
				scripts.put(file.getFileName().toString(), Files.readString(file, StandardCharsets.UTF_8));
			}
		}
		return Migrations.load(scripts);
	}

	/**
	 * Reads the migrations applied, none if no file is given.
	 */
	static List<DatabaseMigration.History> applied(File file) throws Exception {
		List<DatabaseMigration.History> applied = new ArrayList<>();
		if (file == null) {
			return applied;
		}
		JsonNode history = mapper.readTree(Files.readString(file.toPath(), StandardCharsets.UTF_8));
		for (JsonNode each : history.path(HistoryMojo.APPLIED)) {
			String script = each.path("script").asString(null);
			String version = each.path("version").asString(null);
			if ((version == null) && (script != null)) {
				version = DatabaseMigration.version(script);
			}
			if (version == null) {
				continue;
			}
			JsonNode checksum = each.path("checksum");
			applied.add(new DatabaseMigration.History(version, script, checksum.isInt() ? checksum.asInt() : null));
		}
		return applied;
	}

}
