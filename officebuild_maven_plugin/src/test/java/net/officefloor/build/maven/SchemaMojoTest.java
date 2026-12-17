package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import net.officefloor.cloud.database.DatabaseMigration;
import net.officefloor.cloud.database.local.LocalDatabase;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tests the <code>schema</code> and <code>history</code> goals.
 *
 * @author Daniel Sagenschneider
 */
public class SchemaMojoTest {

	/**
	 * Port of the database, apart from that of the goal used for real.
	 */
	private static final int PORT = SchemaMojo.DATABASE_PORT + 1;

	private static final String V1 = "V1__create_item.sql";

	private static final String ITEM = "CREATE TABLE item (id UUID PRIMARY KEY, name TEXT);";

	private static final String V2 = "V2__add_price.sql";

	private static final String PRICE = "ALTER TABLE item ADD COLUMN price NUMERIC(10, 2);";

	private static final ObjectMapper mapper = new ObjectMapper();

	private final List<String> infos = new ArrayList<>();

	@AfterAll
	public static void stop() throws Exception {
		LocalDatabase.stop(PORT);
	}

	/**
	 * Ensures a migration added passes, with the path after the start.
	 */
	@UsesAwsEmulatorTest
	public void added(@TempDir Path base) throws Exception {
		this.mojo(base, Map.of(V1, ITEM), Map.of(V1, ITEM, V2, PRICE), null).execute();
		JsonNode answer = this.answer();
		assertEquals("checked", answer.path("status").asString(), answer.toString());
		assertEquals(List.of(V2), mapper.convertValue(answer.path("path"), List.class));
	}

	/**
	 * Ensures a migration that went live, changed, answers its fixed status.
	 */
	@UsesAwsEmulatorTest
	public void changed(@TempDir Path base) throws Exception {
		SchemaMojo mojo = this.mojo(base, Map.of(V1, ITEM), Map.of(V1, "CREATE TABLE item (id UUID PRIMARY KEY);"),
				null);
		assertThrows(MojoFailureException.class, mojo::execute);
		JsonNode answer = this.answer();
		assertEquals("migration_changed", answer.path("status").asString(), answer.toString());
		assertEquals(V1, answer.path("migration").asString());
		assertTrue(answer.path("message").asString().startsWith("Migration " + V1), answer.toString());
	}

	/**
	 * Ensures the history of the live database is read from its file, with a
	 * migration applied beyond the live code's checked against its checksum.
	 */
	@UsesAwsEmulatorTest
	public void fromHistory(@TempDir Path base) throws Exception {
		Path history = base.resolve("history.json");
		Files.writeString(history, "{\"status\":\"read\",\"applied\":[{\"version\":\"1\",\"script\":\"" + V1
				+ "\"},{\"version\":\"2\",\"script\":\"" + V2 + "\",\"checksum\":1}]}");
		SchemaMojo mojo = this.mojo(base, Map.of(V1, ITEM), Map.of(V1, ITEM, V2, PRICE), history);
		assertThrows(MojoFailureException.class, mojo::execute);
		JsonNode answer = this.answer();
		assertEquals("migration_changed", answer.path("status").asString(), answer.toString());
		assertEquals(V2, answer.path("migration").asString());
	}

	/**
	 * Ensures the history's migrations are read, the version from the script
	 * when not given.
	 */
	@Test
	public void readHistory(@TempDir Path base) throws Exception {
		Path history = base.resolve("history.json");
		Files.writeString(history, "{\"applied\":[{\"version\":\"1\",\"script\":\"" + V1
				+ "\",\"checksum\":-42},{\"script\":\"" + V2 + "\"},{}]}");
		assertEquals(List.of(new DatabaseMigration.History("1", V1, -42), new DatabaseMigration.History("2", V2, null)),
				SchemaMojo.applied(history.toFile()));
		assertEquals(List.of(), SchemaMojo.applied(null));
	}

	/**
	 * Ensures the release's migrations are none without their folder.
	 */
	@Test
	public void noMigrations(@TempDir Path base) throws Exception {
		assertTrue(SchemaMojo.read(base.resolve("missing")).isEmpty());
	}

	/**
	 * Ensures the history answers the migrations applied of each database.
	 */
	@Test
	public void historyAnswer() {
		assertEquals(Map.of("status", "not_deployed"), HistoryMojo.answer(null));
		assertEquals(Map.of("status", "read", "applied", List.of()), HistoryMojo.answer(List.of()));
		Map<String, Object> migration = Map.of("version", "1", "script", V1, "checksum", 7);
		assertEquals(Map.of("status", "read", "applied", List.of(migration)), HistoryMojo.answer(
				List.of(Map.of("cluster", "database", "applied", List.of(migration)), Map.of("other", "kept"))));
	}

	/**
	 * Creates the goal, run in the live code, with its classes holding the
	 * migrations it went live with.
	 */
	private SchemaMojo mojo(Path base, Map<String, String> live, Map<String, String> release, Path history)
			throws Exception {
		Path classes = base.resolve("classes");
		write(classes.resolve("db/migration"), live);
		Path migrations = base.resolve("release");
		write(migrations, release);
		SchemaMojo mojo = new SchemaMojo();
		mojo.releaseMigrations = migrations.toFile();
		mojo.history = (history != null) ? history.toFile() : null;
		mojo.databasePort = PORT;
		mojo.classpathElements = List.of(classes.toString());
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				SchemaMojoTest.this.infos.add(content.toString());
			}
		});
		return mojo;
	}

	private static void write(Path folder, Map<String, String> migrations) throws Exception {
		Files.createDirectories(folder);
		for (Map.Entry<String, String> migration : migrations.entrySet()) {
			Files.writeString(folder.resolve(migration.getKey()), migration.getValue());
		}
	}

	private JsonNode answer() {
		String line = this.infos.stream().filter((info) -> info.startsWith(SchemaMojo.ANSWER_LINE)).findFirst()
				.orElseThrow();
		return mapper.readTree(line.substring(SchemaMojo.ANSWER_LINE.length()));
	}

}
