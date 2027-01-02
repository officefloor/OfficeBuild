package net.officefloor.build.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.awsemulator.AbstractAwsEmulatorConnectJunit;
import net.officefloor.cloud.awsemulator.AwsEmulator;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import net.officefloor.cloud.cloudformation.AfterDeploymentContext;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.ComponentDefinition;
import net.officefloor.cloud.cloudformation.FrontDoor;
import net.officefloor.cloud.cloudformation.Schedules;
import net.officefloor.cloud.cloudformation.LocalMessage;
import net.officefloor.cloud.cloudformation.LocalStandInType;
import net.officefloor.cloud.cloudformation.SeedType;
import net.officefloor.cloud.cloudformation.SessionLookupType;
import net.officefloor.cloud.database.DatabaseSeedType;
import net.officefloor.cloud.database.DsqlDataSource;
import net.officefloor.cloud.database.DsqlDeployment;
import net.officefloor.cloud.database.MigrateDeploymentType;
import net.officefloor.cloud.database.Migrations;
import net.officefloor.cloud.database.local.LocalDatabase;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * Tests the {@link LocalRun}: the application run locally on AWS Emulator in
 * Docker, its usage kept and put back, and each failure's status.
 *
 * @author Daniel Sagenschneider
 */
public class LocalRunTest {

	/**
	 * Port of the emulator, apart from other tests' emulator.
	 */
	private static final int EMULATOR_PORT = 9397;

	/**
	 * Seed failing when its seed data is broken.
	 */
	public static class FailingSeed implements SeedType {

		@Override
		public String getType() {
			return "local-run-test";
		}

		@Override
		public void load(Map<String, Object> settings, Path seed, AfterDeploymentContext context) {
			if (Files.exists(seed.resolve("broken.json"))) {
				throw new IllegalArgumentException("Seed data broken.json key order-1 field total must be text");
			}
		}

		@Override
		public void save(Map<String, Object> settings, Path saved, AfterDeploymentContext context) {
		}

		@Override
		public void restore(Map<String, Object> settings, Path saved, AfterDeploymentContext context) {
		}
	}

	/**
	 * Sessions the application describes, standing in for sign in's.
	 */
	public static class TestSessions implements SessionLookupType {

		@Override
		public String getType() {
			return "local-run-test-sessions";
		}

		@Override
		public Sessions open(Map<String, Object> settings, AfterDeploymentContext context) {
			String cookie = (String) settings.get("cookie");
			return (cookies) -> Optional.ofNullable(cookies.get(cookie))
					.map((session) -> new SignedIn(session.replace("-session", ""), List.of("customer")));
		}
	}

	/**
	 * Whether the stand in was closed once the application stopped.
	 */
	static volatile boolean isStandInClosed = false;

	/**
	 * Stand in for a service the emulator does not serve, answering its setting
	 * on the application's origin.
	 */
	public static class TestStandIn implements LocalStandInType {

		@Override
		public String getType() {
			return "local-run-test-stand-in";
		}

		@Override
		public Started start(Map<String, Object> settings, Path seed, AfterDeploymentContext context) {
			isStandInClosed = false;
			String origin = context.getSetting(FrontDoor.ORIGIN_SETTING);
			String answer = (String) settings.get("answer");
			return new Started() {

				@Override
				public Map<String, com.sun.net.httpserver.HttpHandler> getRoutes() {
					return Map.of("/.local/test/", (exchange) -> {
						byte[] bytes = answer.getBytes(java.nio.charset.StandardCharsets.UTF_8);
						exchange.sendResponseHeaders(200, bytes.length);
						try (java.io.OutputStream output = exchange.getResponseBody()) {
							output.write(bytes);
						}
					});
				}

				@Override
				public Map<String, String> getEnvironment() {
					return Map.of("TEST_STAND_IN", origin + "/.local/test/");
				}

				@Override
				public Optional<java.util.function.Supplier<List<LocalMessage>>> getMessages() {
					return Optional.of(() -> List.of(new LocalMessage("1", LocalMessage.EMAIL, "ada@example.com", null,
							"Hello", 1000, "Caught", null)));
				}

				@Override
				public void close() {
					isStandInClosed = true;
				}
			};
		}
	}

	/**
	 * Makes the application, one component, described as its build describes
	 * it.
	 */
	private static RunDescription application(Path directory, boolean isFailOpen) throws Exception {
		return application(directory, isFailOpen, null);
	}

	/**
	 * Makes the application, with a database of these migrations when given.
	 */
	private static RunDescription application(Path directory, boolean isFailOpen, Map<String, Object> migrations)
			throws Exception {
		CloudFormationTemplate main = new CloudFormationTemplate();
		if (migrations != null) {
			DsqlDeployment.describe(main, "database", DsqlDataSource.ADMIN_USERNAME);
			MigrateDeploymentType.describe(main, "database", DsqlDataSource.ADMIN_USERNAME,
					Migrations.load(migrations));
			DatabaseSeedType.describe(main, "database");
		}
		main.addResource("LogGroupApp", "AWS::Logs::LogGroup",
				Map.of("LogGroupName", CloudFormationTemplate.sub("/aws/lambda/${AWS::StackName}-app")));
		main.addResource("Table", "AWS::DynamoDB::Table",
				Map.of("BillingMode", "PAY_PER_REQUEST", "AttributeDefinitions",
						List.of(Map.of("AttributeName", "pk", "AttributeType", "S")), "KeySchema",
						List.of(Map.of("AttributeName", "pk", "KeyType", "HASH"))));
		main.seed("local-run-test", "local-run-test", Map.of());
		main.localStandIn("local-run-test-stand-in", "local-run-test-stand-in", Map.of("answer", "Stood in"));
		main.sessionLookup("local-run-test-sessions", "local-run-test-sessions", Map.of("cookie", "test_session"));
		main.parameter(FrontDoor.ORIGIN_PARAMETER, "Address", FrontDoor.UNKNOWN_ORIGIN);
		Map<String, Object> variables = new LinkedHashMap<>();
		variables.put("TABLE", CloudFormationTemplate.ref("Table"));
		variables.put("OFFICECLOUD_ORIGIN", CloudFormationTemplate.ref(FrontDoor.ORIGIN_PARAMETER));
		if (isFailOpen) {
			variables.put("TEST_FAIL_OPEN", "true");
		}
		main.addResource("FunctionApp", "AWS::Lambda::Function",
				Map.of("Handler", TestHandler.class.getName() + "::handleRequest", "LoggingConfig",
						Map.of("LogGroup", CloudFormationTemplate.ref("LogGroupApp")), "Environment",
						Map.of("Variables", variables)))
				.notRunLocally();
		Schedules.of(main).target(main.getComponent(), "FunctionApp", "${AWS::StackName}-app");
		Schedules.every(main, "/api/schedule/work", Duration.ofHours(1));
		Path component = directory.resolve("app");
		Path definition = component.resolve("target/classes").resolve(ComponentDefinition.JAR_ENTRY);
		Files.createDirectories(definition.getParent());
		Files.writeString(definition, ComponentDefinition.write(main, "app"));
		Path classes = Path.of(TestHandler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
		RunDescription description = new RunDescription("run-test", List.of(component), List.of(classes.toString()),
				directory, component);
		description.write();
		return description;
	}

	private static LocalRun.Configuration configuration(Path directory, boolean isFailOpen, UsageFiles usage,
			List<String> lines) throws Exception {
		return application(directory, isFailOpen).configure(directory.resolve("work"), (message) -> {
		}).usage(usage).emulator(AwsEmulator.getConfiguredMode(), EMULATOR_PORT).port(0).lines(lines::add);
	}

	/**
	 * Each test run starts with a clean emulator, as the tests' own do.
	 */
	@BeforeAll
	public static void cleanEmulator() throws Exception {
		if (!AbstractAwsEmulatorConnectJunit.isSkipAwsEmulator()) {
			AwsEmulator.stop(EMULATOR_PORT);
		}
	}

	private static String get(LocalRun run, String path) throws Exception {
		HttpClient client = HttpClient.newBuilder().sslContext(run.getUrl().getSslContext()).build();
		return client.send(HttpRequest.newBuilder(URI.create(run.getAddress() + path)).GET().build(),
				HttpResponse.BodyHandlers.ofString()).body();
	}

	private static List<Map<String, String>> query(LocalRun run, String query) throws Exception {
		try (CloudWatchLogsClient logs = run.getEmulator().configure(CloudWatchLogsClient.builder()).build()) {

			// Lines are sent in the background
			for (int i = 0; i < 50; i++) {
				List<Map<String, String>> rows = UsageQuery.run(logs, "/aws/lambda/run-test-app", query,
						Duration.ofDays(1), Clock.systemUTC());
				if (!rows.isEmpty()) {
					return rows;
				}
				Thread.sleep(200);
			}
			return List.of();
		}
	}

	@UsesAwsEmulatorTest
	public void runsKeepingUsage(@TempDir Path directory) throws Exception {
		UsageFiles usage = new UsageFiles(directory.resolve("changes"), "change-2",
				UsageFiles.Prompt.parse("change-2/0003"), UsageFiles.Prompt.parse("change-1/0007"), Clock.systemUTC());
		List<String> lines = new ArrayList<>();
		try (LocalRun run = LocalRun
				.start(configuration(directory, false, usage, lines).requests(directory.resolve("requests.jsonl")))) {
			assertTrue(run.isAlive());

			// Given what Lambda gives it, reaching the emulator
			assertEquals("Hello from /api/orders", get(run, "/api/orders"));
			assertEquals("https://localhost:" + EMULATOR_PORT + " " + run.getAddress(), get(run, "/api/environment"));

			// A stand in served on its origin, which the function reaches, trusting it
			assertEquals("Stood in", get(run, "/.local/test/"));
			assertEquals("Stood in", get(run, "/api/stand-in"));
			assertTrue(lines.stream().anyMatch((line) -> line.startsWith("Opened with table run-test")),
					lines.toString());

			// Messages its stand ins catch, listed on its origin
			assertEquals("{\"messages\":[{\"id\":\"1\",\"kind\":\"email\",\"to\":\"ada@example.com\",\"subject\":\"Hello\","
					+ "\"sent\":1000,\"text\":\"Caught\"}]}", get(run, "/.local/messages/list.json"));

			// Usage kept beside the prompt tried, naming it, and in the log group
			get(run, "/api/alive");
			String kept = Files.readString(directory.resolve("changes/change-2/0003.usage.jsonl"));
			assertTrue(kept.contains("\"change\":\"change-2\",\"prompt\":\"0003\""), kept);
			assertEquals(List.of(Map.of("prompt", "0003", "count(*)", "1")),
					query(run, "filter ispresent(usage) | stats count(*) by prompt"));

			// Each request recorded, with who made it
			HttpClient client = HttpClient.newBuilder().sslContext(run.getUrl().getSslContext()).build();
			client.send(HttpRequest.newBuilder(URI.create(run.getAddress() + "/api/orders/42"))
					.header("Cookie", "test_session=alice-session").GET().build(), HttpResponse.BodyHandlers.ofString());
			List<String> requests = Files.readAllLines(directory.resolve("requests.jsonl"));
			assertTrue(requests.get(0).contains("\"method\":\"GET\",\"path\":\"/api/orders\",\"status\":200}"),
					requests.toString());
			assertTrue(requests.get(requests.size() - 1).endsWith(
					"\"method\":\"GET\",\"path\":\"/api/orders/{id}\",\"status\":200,\"user\":\"alice\",\"groups\":[\"customer\"]}"),
					requests.toString());

			// Work on a schedule, which its rule is not there to call, and is no one's request
			run.getUrl().callSchedule("/api/schedule/work");
			for (int i = 0; (i < 50) && lines.stream().noneMatch((line) -> line.startsWith("Scheduled ")); i++) {
				Thread.sleep(100); // its lines come in the background
			}
			assertTrue(lines.contains("Scheduled {\"officecloudSchedule\":\"/api/schedule/work\"}"), lines.toString());
			assertThrows(java.io.IOException.class, () -> run.getUrl().callSchedule("/api/schedule/fails"));
			assertEquals(requests, Files.readAllLines(directory.resolve("requests.jsonl")));

			// Describes itself for others
			String described = Files.readString(directory.resolve("work").resolve(LocalRun.RUN_FILE));
			assertTrue(described.contains("\"logGroup\":\"/aws/lambda/run-test-app\""), described);
			assertTrue(described.contains("\"messages\":\"/.local/messages/list.json\""), described);
			assertTrue(Files.readString(directory.resolve("work").resolve(LocalRun.CERTIFICATE_FILE))
					.startsWith("-----BEGIN CERTIFICATE-----"));
		}
		assertTrue(isStandInClosed, "Stand in closed as the application stops");
		assertTrue(Files.exists(directory.resolve("work").resolve(LocalRun.RUN_FILE)),
				"Kept once stopped, so usage can still be asked");

		// What was deployed is removed, so the usage of the change and where it started is put back
		Path started = directory.resolve("changes/change-1/0007.usage.jsonl");
		Files.createDirectories(started.getParent());
		Files.writeString(started, "{\"usage\":\"page\",\"visit\":\"visit-0001\",\"path\":\"/\",\"change\":"
				+ "\"change-1\",\"prompt\":\"0007\",\"time\":\"" + java.time.Instant.now().minusSeconds(600) + "\"}\n");
		Path other = directory.resolve("changes/change-1/0006.usage.jsonl");
		Files.copy(started, other);
		try (LocalRun run = LocalRun.start(configuration(directory, false, usage, new ArrayList<>()))) {
			assertEquals(List.of(Map.of("prompt", "0003", "count(*)", "1"), Map.of("prompt", "0007", "count(*)", "1")),
					query(run, "filter ispresent(usage) | stats count(*) by prompt | sort prompt"));
		}
	}

	@UsesAwsEmulatorTest
	public void seedDataNotLoaded(@TempDir Path directory) throws Exception {
		Files.createDirectories(directory.resolve("seed"));
		Files.writeString(directory.resolve("seed/broken.json"), "{}");
		LocalRun.RunFailure failure = assertThrows(LocalRun.RunFailure.class,
				() -> LocalRun.start(configuration(directory, false, null, new ArrayList<>())));
		assertEquals(LocalRun.Status.SEED_NOT_LOADED, failure.getStatus());
		assertEquals("seed_not_loaded", failure.getStatus().getName());
		assertEquals("Seed data local-run-test not loaded: Seed data broken.json key order-1 field total must be text",
				failure.getMessage());
	}

	@UsesAwsEmulatorTest
	public void applicationNotStarted(@TempDir Path directory) throws Exception {
		LocalRun.RunFailure failure = assertThrows(LocalRun.RunFailure.class,
				() -> LocalRun.start(configuration(directory, true, null, new ArrayList<>())));
		assertEquals(LocalRun.Status.APPLICATION_NOT_STARTED, failure.getStatus());
		assertTrue(failure.getMessage().contains("Told to fail"), failure.getMessage());
	}

	@UsesAwsEmulatorTest
	public void runsWithDatabase(@TempDir Path directory) throws Exception {
		Map<String, Object> migrations = Map.of("V1__create_item.sql",
				"CREATE TABLE item (id UUID PRIMARY KEY, name TEXT);", "V2__index_name.sql",
				"CREATE INDEX ASYNC item_name ON item (name);");
		Files.createDirectories(directory.resolve("seed/database"));
		Files.writeString(directory.resolve("seed/database/items.sql"),
				"INSERT INTO item (id, name) VALUES ('00000000-0000-0000-0000-000000000001', 'Tea');");
		int databasePort = EMULATOR_PORT - LocalRun.DATABASE_PORT_OFFSET;
		LocalDatabase.stop(databasePort);
		List<String> progress = new ArrayList<>();
		LocalRun.Configuration configuration = application(directory, false, migrations)
				.configure(directory.resolve("work"), progress::add)
				.emulator(AwsEmulator.getConfiguredMode(), EMULATOR_PORT).port(0);
		try {
			for (int run = 0; run < 2; run++) {
				try (LocalRun started = LocalRun.start(configuration)) {

					// Told where the database is
					assertEquals("127.0.0.1:" + databasePort, get(started, "/api/database"));

					// Migrated, then seeded, afresh for each run
					try (java.sql.Connection connection = LocalDatabase
							.ensureRunning(LocalDatabase.getConfiguredMode(), databasePort, Duration.ofSeconds(30),
									(message) -> {
									})
							.getConnection()) {
						java.sql.ResultSet rs = connection.createStatement().executeQuery("SELECT name FROM item");
						assertTrue(rs.next(), "Seeded");
						assertEquals("Tea", rs.getString(1));
						assertFalse(rs.next(), "Seeded once: " + progress);
						rs = connection.createStatement()
								.executeQuery("SELECT 1 FROM pg_indexes WHERE indexname = 'item_name'");
						assertTrue(rs.next(), "Index made without ASYNC");
					}
					assertTrue(progress.contains("Applied migration V2__index_name.sql"), progress.toString());
				}
				progress.clear();
			}
		} finally {
			LocalDatabase.stop(databasePort);
		}
	}

	@UsesAwsEmulatorTest
	public void migrationNotApplied(@TempDir Path directory) throws Exception {
		Map<String, Object> migrations = Map.of("V1__create_item.sql",
				"CREATE TABLE item (id UUID PRIMARY KEY);\nALTER TABLE item ADD COLUMN name TEXT;");
		int databasePort = EMULATOR_PORT - LocalRun.DATABASE_PORT_OFFSET;
		try {
			LocalRun.RunFailure failure = assertThrows(LocalRun.RunFailure.class,
					() -> LocalRun.start(application(directory, false, migrations)
							.configure(directory.resolve("work"), (message) -> {
							}).emulator(AwsEmulator.getConfiguredMode(), EMULATOR_PORT).port(0)));
			assertEquals(LocalRun.Status.MIGRATION_NOT_APPLIED, failure.getStatus());
			assertEquals("migration_refused", failure.getReason());
			assertTrue(failure.getMessage().startsWith("Migration V1__create_item.sql on line 2 holds more than one"),
					failure.getMessage());
		} finally {
			LocalDatabase.stop(databasePort);
		}
	}

	@UsesAwsEmulatorTest
	public void emulatorKeptRunning(@TempDir Path directory) throws Exception {
		try (LocalRun run = LocalRun.start(configuration(directory, false, null, new ArrayList<>()))) {
			try (DynamoDbClient dynamo = run.getEmulator().configure(DynamoDbClient.builder()).build()) {
				String table = dynamo.listTables().tableNames().stream().filter((name) -> name.startsWith("run-test"))
						.findFirst().orElseThrow();
				dynamo.putItem((request) -> request.tableName(table)
						.item(Map.of("pk", AttributeValue.fromS("made-while-trying"))));
			}
		}
		assertTrue(AwsEmulator.tryConnect(EMULATOR_PORT).isPresent(), "Kept running once stopped");

		// Started quickly, with what was there before removed
		List<String> progress = new ArrayList<>();
		LocalRun.Configuration again = configuration(directory, false, null, new ArrayList<>())
				.progress(progress::add);
		long start = System.currentTimeMillis();
		try (LocalRun run = LocalRun.start(again)) {
			long took = System.currentTimeMillis() - start;
			assertTrue(progress.stream().noneMatch((message) -> message.startsWith("Starting AWS Emulator")),
					progress.toString());
			assertTrue(progress.contains("Removing run-test"), progress.toString());
			try (DynamoDbClient dynamo = run.getEmulator().configure(DynamoDbClient.builder()).build()) {
				String table = dynamo.listTables().tableNames().stream().filter((name) -> name.startsWith("run-test"))
						.findFirst().orElseThrow();
				assertEquals(0, dynamo.scan((request) -> request.tableName(table)).count(), "Only the seed data");
			}
			System.out.println("Run again in " + took + " ms");
		}
	}

	@UsesAwsEmulatorTest
	public void leftoverRestartsClean(@TempDir Path directory) throws Exception {

		// Something left in the emulator stopping the application deploying
		try (LocalRun run = LocalRun.start(configuration(directory, false, null, new ArrayList<>()))) {
			// Running, so the emulator is up
		}
		AwsEmulator emulator = AwsEmulator.connect(EMULATOR_PORT, Duration.ofSeconds(5));
		try (CloudWatchLogsClient logs = emulator.configure(CloudWatchLogsClient.builder()).build()) {
			logs.deleteLogGroup((request) -> request.logGroupName("/aws/lambda/run-test-app"));
		}
		try (CloudFormationClient cloudFormation = emulator.configure(CloudFormationClient.builder()).build()) {
			cloudFormation.deleteStack((request) -> request.stackName("run-test"));
		}
		try (CloudWatchLogsClient logs = emulator.configure(CloudWatchLogsClient.builder()).build()) {
			for (int i = 0; i < 50; i++) {
				try {
					logs.createLogGroup((request) -> request.logGroupName("/aws/lambda/run-test-app"));
					break;
				} catch (Exception ex) {
					Thread.sleep(200); // until the stack is removed
				}
			}
		}

		// Started clean, so it runs as it would
		List<String> progress = new ArrayList<>();
		try (LocalRun run = LocalRun.start(
				configuration(directory, false, null, new ArrayList<>()).progress(progress::add))) {
			assertEquals("Hello from /api/orders", get(run, "/api/orders"));
			assertTrue(progress.stream().anyMatch((message) -> message.startsWith("Starting AWS Emulator afresh")),
					progress.toString());
		}
	}

	@UsesAwsEmulatorTest
	public void runsForBlackBoxTests(@TempDir Path directory) throws Exception {
		application(directory, false);
		Path data = Files.createDirectories(directory.resolve("tests/data"));
		List<String> output = new ArrayList<>();
		LocalRunExtension extension = new LocalRunExtension().project(directory).seed(data)
				.emulatorPort(EMULATOR_PORT).output(output::add);
		extension.start();
		try {
			HttpClient client = HttpClient.newBuilder().sslContext(extension.getFunctionUrl().getSslContext()).build();
			assertEquals("Hello from /api/orders", client.send(
					HttpRequest.newBuilder(extension.getUrl().resolve("/api/orders")).GET().build(),
					HttpResponse.BodyHandlers.ofString()).body());
			assertTrue(output.contains("Loading seed data local-run-test"), output.toString());
			assertTrue(extension.getEmulator().getEndpoint().toString().endsWith(":" + EMULATOR_PORT));
		} finally {
			extension.stop();
		}
		assertThrows(IllegalStateException.class, extension::getUrl, "Stopped");
	}

	@Test
	public void functionEndsWithWhatStartedIt(@TempDir Path directory) throws Exception {
		Path classes = Path.of(TestHandler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
		Path runner = FunctionProcess.writeRunner(directory.resolve("runner"));
		Process function = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
				classes + java.io.File.pathSeparator + runner, FunctionRunner.class.getName(),
				String.valueOf(FunctionProcess.freePort()), TestHandler.class.getName() + "::handleRequest")
				.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
		try {
			Thread.sleep(1000);
			assertTrue(function.isAlive(), "Runs while what started it runs");

			// Its input closes as what started it ends, however it ends
			function.getOutputStream().close();
			assertTrue(function.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "Ended");
		} finally {
			function.destroyForcibly();
		}
	}

	@Test
	public void describedByTheBuild(@TempDir Path directory) throws Exception {
		Files.createDirectories(directory.resolve("changes"));
		Path project = Files.createDirectories(directory.resolve("app"));
		assertEquals(directory, RunDescription.findApplicationFolder(project));
		RunDescription description = new RunDescription("shop", List.of(project, directory.resolve("web")),
				List.of("app/target/classes"), directory, project);
		description.write();

		// Found from the project or the application's folder
		for (Path folder : new Path[] { project, directory }) {
			RunDescription found = RunDescription.find(folder);
			assertEquals("shop", found.getApplication());
			assertEquals(directory, found.getApplicationFolder());
			assertEquals(project, found.getProject());
		}
		IllegalStateException notBuilt = assertThrows(IllegalStateException.class,
				() -> RunDescription.find(directory.resolve("changes")));
		assertTrue(notBuilt.getMessage().contains("Build it first"), notBuilt.getMessage());
	}

	@Test
	public void onlyUsageLinesKept(@TempDir Path directory) throws Exception {
		UsageFiles usage = new UsageFiles(directory, "c", UsageFiles.Prompt.parse("c/0001"), null, Clock.systemUTC());
		assertTrue(usage.keep("INFO: started").isEmpty());
		assertTrue(usage.keep("{\"level\":\"info\"}").isEmpty());
		assertTrue(usage.keep("{\"usage\":\"other\"}").isEmpty());
		assertTrue(usage.keep("{\"usage\":\"error\",\"message\":\"Failed\"}").isPresent());
		assertEquals(1, Files.readAllLines(directory.resolve("c/0001.usage.jsonl"), StandardCharsets.UTF_8).size());
	}

	@Test
	public void promptsAreNames() {
		assertThrows(IllegalArgumentException.class, () -> UsageFiles.Prompt.parse("../0001"));
		assertThrows(IllegalArgumentException.class, () -> UsageFiles.Prompt.parse("c/../x"));
		assertThrows(IllegalArgumentException.class, () -> UsageFiles.Prompt.parse("0001"));
		assertEquals("0001", UsageFiles.Prompt.parse("c/0001").getPrompt());
	}

}
