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
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests checking the tests as they are now against the code of an earlier
 * commit, with Git itself, and Maven stood in for by a check that each test's
 * word is in the code.
 *
 * @author Daniel Sagenschneider
 */
public class CheckBeforeTest {

	@TempDir
	Path folder;

	private PasswordPage passwords;

	private String before;

	/**
	 * Folders Maven was run in, with its arguments.
	 */
	private final List<Path> mavenFolders = new ArrayList<>();

	private final List<List<String>> mavenRuns = new ArrayList<>();

	/**
	 * Folders the components were started for.
	 */
	private final List<Path> started = new ArrayList<>();

	private final List<String> problems = new ArrayList<>();

	private final List<String> progress = new ArrayList<>();

	@BeforeEach
	public void project() throws Exception {
		ProjectTest.backAndFront(this.folder);
		Files.writeString(this.folder.resolve(".gitignore"), "node_modules/\ntarget/\n");
		this.write("app/Greeting.java", "greeting\n");
		this.write("tests/greeting.spec.ts", "needs greeting\n");
		this.git("init", "--quiet", "--initial-branch=main");
		this.commit("Set up");
		this.before = this.git("rev-parse", "HEAD").strip();

		// The change, with its code committed and its tests not yet
		this.git("switch", "--quiet", "--create", "change");
		this.write("app/Orders.java", "orders\n");
		this.commit("Take orders");
		this.write("tests/node_modules/package/index.js", "installed, so ignored\n");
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
			// Each test needs its word in the code
			try (Stream<Path> tests = Files.walk(directory.resolve("tests"))) {
				for (Path test : tests.filter(Files::isRegularFile).toList()) {
					String needs = Files.readString(test).lines().findFirst().orElse("").strip();
					if (needs.startsWith("needs ") && !this.inCode(directory, needs.substring("needs ".length()))) {
						output.accept("[ERROR] " + directory.relativize(test) + " failed");
						return 1;
					}
				}
			} catch (Exception ex) {
				throw new RuntimeException(ex);
			}
			return 0;
		}, this.passwords, List.of(), List.of(), (other, problems) -> {
			this.started.add(other);
			problems.addAll(this.problems);
			return List.of();
		});
	}

	@Test
	public void aTestOfWhatIsNewFailsBefore() throws Exception {
		this.write("tests/orders.spec.ts", "needs orders\n");
		String status = this.git("status", "--porcelain");
		OfficeBuildTools.Outcome outcome = this.tools().checkBefore(this.before, Map.of(), null, this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals(OfficeBuildTools.CHECK_FAILED, outcome.getDetails().get(OfficeBuildTools.STATUS));
		assertTrue(outcome.getMessage().contains("tests/orders.spec.ts failed"), outcome.getMessage());

		// Checked in a folder of its own, verified, never installed
		assertEquals(1, this.mavenFolders.size());
		assertNotEquals(this.folder, this.mavenFolders.get(0));
		assertEquals(List.of(this.mavenFolders.get(0)), this.started, "Its components started there");
		assertEquals(List.of("-B", "verify"), this.mavenRuns.get(0));

		// The project left as it was, and the folder gone
		assertEquals(status, this.git("status", "--porcelain"));
		assertEquals("change", this.git("branch", "--show-current").strip());
		assertFalse(Files.exists(this.mavenFolders.get(0)));
		assertEquals(1, this.git("worktree", "list").strip().lines().count(), "No worktree left");
	}

	@Test
	public void testsOfWhatWasThereAlreadyPassBefore() throws Exception {
		this.write("tests/greeting.spec.ts", "needs greeting\n// more of the greeting\n");
		OfficeBuildTools.Outcome outcome = this.tools().checkBefore(this.before, Map.of(), null, this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals(OfficeBuildTools.CHECKED, outcome.getDetails().get(OfficeBuildTools.STATUS));
	}

	@Test
	public void theTestsAsTheyAreNow() throws Exception {
		// Removed from the change, so not checked before
		this.write("tests/orders.spec.ts", "needs orders\n");
		this.commit("Test orders");
		Files.delete(this.folder.resolve("tests/orders.spec.ts"));
		OfficeBuildTools.Outcome outcome = this.tools().checkBefore(this.before, Map.of(), null, this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
	}

	@Test
	public void notCheckedWithoutTheEarlierCode() throws Exception {
		OfficeBuildTools tools = this.tools();
		for (String revision : List.of("no-such-commit", "--output=x", "", " ")) {
			OfficeBuildTools.Outcome outcome = tools.checkBefore(revision, Map.of(), null, this.progress::add);
			assertEquals(OfficeBuildTools.NOT_CHECKED, outcome.getDetails().get(OfficeBuildTools.STATUS), revision);
		}
		assertTrue(this.mavenRuns.isEmpty());
		assertEquals(1, this.git("worktree", "list").strip().lines().count(), "No worktree left");
	}

	@Test
	public void notCheckedWhenAComponentDoesNotStart() throws Exception {
		this.problems.add("The MCP server of web could not be started");
		OfficeBuildTools.Outcome outcome = this.tools().checkBefore(this.before, Map.of(), null, this.progress::add);
		assertEquals(OfficeBuildTools.NOT_CHECKED, outcome.getDetails().get(OfficeBuildTools.STATUS));
		assertTrue(this.mavenRuns.isEmpty());
	}

	private boolean inCode(Path directory, String word) throws Exception {
		try (Stream<Path> code = Files.walk(directory.resolve("app"))) {
			for (Path file : code.filter((path) -> path.toString().endsWith(".java")).toList()) {
				if (Files.readString(file).contains(word)) {
					return true;
				}
			}
		}
		return false;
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
