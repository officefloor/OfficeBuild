package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests checking the project's migrations against the code that is live, with
 * Git itself, and Maven stood in for by an answer of
 * <code>officebuild:schema</code>.
 *
 * @author Daniel Sagenschneider
 */
public class CheckSchemaTest {

	@TempDir
	Path folder;

	private PasswordPage passwords;

	private String live;

	/**
	 * Line Maven answers, or <code>null</code> for none.
	 */
	private String answer = OfficeBuildTools.SCHEMA_ANSWER + "{\"status\":\"checked\",\"path\":[\"V2__add_price.sql\"]}";

	private final List<Path> mavenFolders = new ArrayList<>();

	private final List<List<String>> mavenRuns = new ArrayList<>();

	/**
	 * Whether the live code was there as Maven ran.
	 */
	private boolean isLiveThere = false;

	private final List<String> progress = new ArrayList<>();

	@BeforeEach
	public void project() throws Exception {
		ProjectTest.backAndFront(this.folder);
		Files.writeString(this.folder.resolve(".gitignore"), "node_modules/\ntarget/\n");
		this.write("app/" + OfficeBuildTools.MIGRATIONS + "/V1__create_item.sql", "CREATE TABLE item (id UUID);\n");
		this.git("init", "--quiet", "--initial-branch=main");
		this.commit("Go live");
		this.live = this.git("rev-parse", "HEAD").strip();

		// The release, with a migration added
		this.git("switch", "--quiet", "--create", "release");
		this.write("app/" + OfficeBuildTools.MIGRATIONS + "/V2__add_price.sql",
				"ALTER TABLE item ADD COLUMN price NUMERIC(10, 2);\n");
		this.passwords = new PasswordPage();
	}

	@AfterEach
	public void stop() {
		this.passwords.close();
	}

	private OfficeBuildTools tools() {
		return new OfficeBuildTools(this.folder, (directory, arguments, environment, output) -> {
			this.mavenFolders.add(directory);
			this.mavenRuns.add(arguments);
			this.isLiveThere = Files.isRegularFile(directory.resolve("app/" + OfficeBuildTools.MIGRATIONS
					+ "/V1__create_item.sql"))
					&& !Files.exists(directory.resolve("app/" + OfficeBuildTools.MIGRATIONS + "/V2__add_price.sql"));
			if (this.answer != null) {
				output.accept("[INFO] " + this.answer);
			}
			return this.answer.contains("\"checked\"") ? 0 : 1;
		}, this.passwords, List.of(), List.of(), (other, problems) -> List.of());
	}

	@Test
	public void checkedInTheCodeThatIsLive() throws Exception {
		Path history = this.folder.resolve(".release/history.json");
		String status = this.git("status", "--porcelain");
		OfficeBuildTools.Outcome outcome = this.tools().checkSchema(this.live, history, this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals(OfficeBuildTools.CHECKED, outcome.getDetails().get(OfficeBuildTools.STATUS));
		assertEquals(List.of("V2__add_price.sql"), outcome.getDetails().get("path"));

		// In a folder of its own, of the live code, given the release's migrations
		assertEquals(1, this.mavenFolders.size());
		assertNotEquals(this.folder, this.mavenFolders.get(0));
		assertTrue(this.isLiveThere, "Should be the code that is live");
		Path migrations = this.folder.resolve("app").resolve(OfficeBuildTools.MIGRATIONS).toAbsolutePath().normalize();
		assertEquals(List.of("-B", "-pl", "app", "compile", OfficeBuildTools.PLUGIN + ":schema",
				"-Dofficebuild.releaseMigrations=" + migrations, "-Dofficebuild.history=" + history.toAbsolutePath()),
				this.mavenRuns.get(0));

		// The project left as it was, and the folder gone
		assertEquals(status, this.git("status", "--porcelain"));
		assertEquals("release", this.git("branch", "--show-current").strip());
		assertFalse(Files.exists(this.mavenFolders.get(0)));
		assertEquals(1, this.git("worktree", "list").strip().lines().count(), "No worktree left");
	}

	@Test
	public void withoutHistory() throws Exception {
		OfficeBuildTools.Outcome outcome = this.tools().checkSchema(this.live, null, this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertFalse(this.mavenRuns.get(0).stream().anyMatch((argument) -> argument.startsWith("-Dofficebuild.history")));
	}

	@Test
	public void answersItsStatus() throws Exception {
		this.answer = OfficeBuildTools.SCHEMA_ANSWER
				+ "{\"status\":\"schema_cleaned_too_soon\",\"message\":\"After migration V2__add_price.sql, ...\","
				+ "\"migration\":\"V2__add_price.sql\"}";
		OfficeBuildTools.Outcome outcome = this.tools().checkSchema(this.live, null, this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("schema_cleaned_too_soon", outcome.getDetails().get(OfficeBuildTools.STATUS));
		assertEquals("V2__add_price.sql", outcome.getDetails().get("migration"));
		assertEquals("After migration V2__add_price.sql, ...", outcome.getMessage());
	}

	@Test
	public void notCheckedWhenNotBuilt() throws Exception {
		this.answer = "BUILD FAILURE";
		OfficeBuildTools.Outcome outcome = this.tools().checkSchema(this.live, null, this.progress::add);
		assertEquals(OfficeBuildTools.NOT_CHECKED, outcome.getDetails().get(OfficeBuildTools.STATUS));
		assertEquals(1, this.git("worktree", "list").strip().lines().count(), "No worktree left");
	}

	@Test
	public void notCheckedWithoutTheLiveCode() throws Exception {
		OfficeBuildTools tools = this.tools();
		for (String revision : List.of("no-such-commit", "--output=x", "", " ")) {
			OfficeBuildTools.Outcome outcome = tools.checkSchema(revision, null, this.progress::add);
			assertEquals(OfficeBuildTools.NOT_CHECKED, outcome.getDetails().get(OfficeBuildTools.STATUS), revision);
		}
		assertTrue(this.mavenRuns.isEmpty());
		assertEquals(1, this.git("worktree", "list").strip().lines().count(), "No worktree left");
	}

	private void write(String path, String content) throws Exception {
		Path file = this.folder.resolve(path);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content);
	}

	private void commit(String message) throws Exception {
		this.git("add", "--all");
		this.git("-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "--quiet", "--message",
				message);
	}

	private String git(String... arguments) throws Exception {
		Git.Result result = Git.run(this.folder, arguments);
		assertEquals(0, result.exit(), result.output());
		return result.output();
	}

}
