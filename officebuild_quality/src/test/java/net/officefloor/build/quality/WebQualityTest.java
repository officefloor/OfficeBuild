package net.officefloor.build.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests checking the quality of a front end, with the checker as installed in
 * this module's <code>web</code> folder.
 *
 * @author Daniel Sagenschneider
 */
public class WebQualityTest {

	/**
	 * The checker, installed by pnpm, as <code>test-local.sh</code> does.
	 */
	private static final Path CHECKER = Path.of("web").toAbsolutePath();

	@TempDir
	Path folder;

	private final List<List<String>> commands = new ArrayList<>();

	@Test
	public void formatsThenFindsEachProblem() throws Exception {
		this.write("web/src/api.ts", "export function same(a: any) {\n  return a == 1\n}\n");
		WebQuality.Answer answer = this.checker().check(this.folder, this.folder.resolve("web"));
		assertEquals(List.of("web/src/api.ts"), answer.formatted());
		assertEquals("export function same(a: any) {\n  return a == 1;\n}\n",
				Files.readString(this.folder.resolve("web/src/api.ts")));
		assertEquals(List.of(new Problem("web/src/api.ts", 1, "@typescript-eslint/no-explicit-any",
				"Unexpected any. Specify a different type."),
				new Problem("web/src/api.ts", 2, "eqeqeq", "Expected '===' and instead saw '=='.")),
				answer.problems());
		assertFalse(answer.isPassed());
	}

	@Test
	public void findsWhatDsqlRefusesInTheMigrations() throws Exception {
		String migrations = "app/src/main/resources/db/migration";
		this.write(migrations + "/V1__item.sql", "CREATE TABLE item (id UUID PRIMARY KEY, name VARCHAR(100));\n");
		this.write(migrations + "/V2__item_name.sql", "CREATE INDEX item_name ON item (name);\n");
		this.write(migrations + "/V3__item_size.sql",
				"ALTER TABLE item ADD COLUMN size INTEGER;\nALTER TABLE item ADD COLUMN note TEXT;\n");
		WebQuality.Answer answer = this.checker().migrations(this.folder, this.folder.resolve(migrations));
		assertEquals(List.of(), answer.formatted());
		assertEquals(List.of(migrations + "/V2__item_name.sql 1 dsql-lint/index_async",
				migrations + "/V3__item_size.sql 1 dsql-lint/multi_ddl_transaction"),
				answer.problems().stream().map((problem) -> problem.file() + " " + problem.line() + " " + problem.rule())
						.toList());
		assertFalse(answer.isPassed());
	}

	@Test
	public void passesMigrationsDsqlAccepts() throws Exception {
		this.write("db/V1__item.sql", "CREATE TABLE item (id UUID PRIMARY KEY, name VARCHAR(100));\n");
		this.write("db/V2__item_name.sql", "CREATE INDEX ASYNC item_name ON item (name);\n");
		assertTrue(this.checker().migrations(this.folder, this.folder.resolve("db")).isPassed());
	}

	@Test
	public void passesCleanCode() throws Exception {
		this.write("web/src/api.ts", "export const greeting = 'Hello';\n");
		WebQuality.Answer answer = this.checker().check(this.folder, this.folder.resolve("web"));
		assertTrue(answer.isPassed());
		assertEquals(List.of(), answer.formatted());
	}

	@Test
	public void theTemplatesCodePasses() throws Exception {
		Path template = Path.of(System.getProperty("user.home"), "OfficeTemplate", "web");
		if (Files.isDirectory(template.resolve("src"))) {
			Path copy = this.folder.resolve("web");
			Files.createDirectories(copy);
			Files.writeString(copy.resolve("vite.config.ts"), Files.readString(template.resolve("vite.config.ts")));
			try (var files = Files.walk(template.resolve("src"))) {
				for (Path file : files.filter(Files::isRegularFile).toList()) {
					this.write("web/" + template.relativize(file), Files.readString(file));
				}
			}
			WebQuality.Answer answer = this.checker().check(this.folder, copy);
			assertEquals(List.of(), answer.problems());
			assertEquals(List.of(), answer.formatted(), "Already formatted");
		}
	}

	@Test
	public void installsOnceFromItsLockFile() throws Exception {
		List<String> progress = new ArrayList<>();
		WebQuality.Commands pnpm = (directory, command, output) -> {
			this.commands.add(command);
			Files.createDirectories(directory.resolve("node_modules"));
			Files.writeString(directory.resolve("node_modules/.modules.yaml"), "installed");
			return 0;
		};
		WebQuality quality = WebQuality.install(this.folder, pnpm, progress::add);
		Path installed = quality.getInstalled();
		assertTrue(installed.startsWith(this.folder.resolve(".officebuild/quality/web")), installed.toString());
		for (String file : WebQuality.FILES) {
			assertEquals(Files.readString(CHECKER.resolve(file)), Files.readString(installed.resolve(file)), file);
		}
		assertEquals(List.of(List.of("pnpm", "install", "--frozen-lockfile", "--prod", "--ignore-scripts")),
				this.commands);
		assertEquals(List.of("Installing the front end's checker"), progress);

		// Installed already, so not again
		assertEquals(installed, WebQuality.install(this.folder, pnpm, progress::add).getInstalled());
		assertEquals(1, this.commands.size());

		// An install stopped part way is installed again
		Files.delete(installed.resolve("node_modules/.modules.yaml"));
		WebQuality.install(this.folder, pnpm, progress::add);
		assertEquals(2, this.commands.size());
	}

	@Test
	public void saysWhenItCanNotInstall() throws Exception {
		IOException failure = assertThrows(IOException.class, () -> WebQuality.install(this.folder,
				(directory, command, output) -> {
					output.accept("ERR_PNPM_FETCH_404 no such package");
					return 1;
				}, (message) -> {
				}));
		assertTrue(failure.getMessage().contains("ERR_PNPM_FETCH_404"), failure.getMessage());
	}

	@Test
	public void saysWhenItCanNotCheck() throws Exception {
		WebQuality quality = new WebQuality((directory, command, output) -> {
			output.accept("node: not found");
			return 127;
		}, CHECKER);
		IOException failure = assertThrows(IOException.class,
				() -> quality.check(this.folder, this.folder.resolve("web")));
		assertTrue(failure.getMessage().contains("node: not found"), failure.getMessage());
	}

	@Test
	public void readsWhichLinesTheTestsRan() throws Exception {
		WebQuality quality = new WebQuality((directory, command, output) -> {
			this.commands.add(command);
			output.accept("OFFICEBUILD_LINES src/api.ts\t1,3\t4");
			output.accept("OFFICEBUILD_LINES src/none.ts\t\t2");
			output.accept("Other output");
			return 0;
		}, CHECKER);
		Map<String, Map<Integer, Boolean>> lines = quality.coverage(this.folder, this.folder.resolve("web"),
				this.folder.resolve("coverage"));
		assertEquals(Map.of("web/src/api.ts", Map.of(1, true, 3, true, 4, false), "web/src/none.ts", Map.of(2, false)),
				lines);
		assertEquals(List.of("node", CHECKER.resolve("coverage.js").toString(), this.folder.resolve("web").toString(),
				this.folder.resolve("coverage").toString()), this.commands.get(0));
	}

	@Test
	public void nothingBuiltNoLines() throws Exception {
		Files.createDirectories(this.folder.resolve("web"));
		assertEquals(Map.of(), this.checker().coverage(this.folder, this.folder.resolve("web"),
				this.folder.resolve("coverage")));
	}

	private WebQuality checker() {
		return new WebQuality(WebQuality.PROCESSES, CHECKER);
	}

	private void write(String file, String content) throws Exception {
		Path path = this.folder.resolve(file);
		Files.createDirectories(path.getParent());
		Files.writeString(path, content);
	}

}
