package net.officefloor.build.maven.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import net.officefloor.cloud.cloudformation.AfterDeploymentContext;
import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.FrontDoor;
import net.officefloor.cloud.cloudformation.SeedType;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;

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
	}

	/**
	 * Writes the application's deployment, as the key command does.
	 */
	private static Path deployment(Path directory, boolean isFailOpen) throws Exception {
		CloudFormationTemplate main = new CloudFormationTemplate();
		main.addResource("LogGroupApp", "AWS::Logs::LogGroup",
				Map.of("LogGroupName", CloudFormationTemplate.sub("/aws/lambda/${AWS::StackName}-app")));
		main.addResource("Table", "AWS::DynamoDB::Table",
				Map.of("BillingMode", "PAY_PER_REQUEST", "AttributeDefinitions",
						List.of(Map.of("AttributeName", "pk", "AttributeType", "S")), "KeySchema",
						List.of(Map.of("AttributeName", "pk", "KeyType", "HASH"))));
		main.seed("local-run-test", "local-run-test", Map.of());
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
		Path deployment = directory.resolve("deployment");
		ApplicationAssembly.write(main, List.of("app"), deployment);
		return deployment;
	}

	private static LocalRun.Configuration configuration(Path directory, boolean isFailOpen, UsageFiles usage,
			List<String> lines) throws Exception {
		Path classes = Path.of(TestHandler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
		return new LocalRun.Configuration(deployment(directory, isFailOpen), "run-test", List.of(classes.toString()),
				directory.resolve("seed"), directory.resolve("work")).usage(usage)
				.emulator(LocalEmulator.Mode.DOCKER, EMULATOR_PORT).port(0).lines(lines::add);
	}

	private static String get(LocalRun run, String path) throws Exception {
		HttpClient client = HttpClient.newBuilder().sslContext(run.getUrl().getSslContext()).build();
		return client.send(HttpRequest.newBuilder(URI.create(run.getAddress() + path)).GET().build(),
				HttpResponse.BodyHandlers.ofString()).body();
	}

	private static List<Map<String, String>> query(LocalRun run, String query) throws Exception {
		try (LocalEmulator emulator = LocalEmulator.connect(EMULATOR_PORT);
				CloudWatchLogsClient logs = emulator.configure(CloudWatchLogsClient.builder()).build()) {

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
		try (LocalRun run = LocalRun.start(configuration(directory, false, usage, lines))) {
			assertTrue(run.isAlive());

			// Given what Lambda gives it, reaching the emulator
			assertEquals("Hello from /api/orders", get(run, "/api/orders"));
			assertEquals("https://localhost:" + EMULATOR_PORT + " " + run.getAddress(), get(run, "/api/environment"));
			assertTrue(lines.stream().anyMatch((line) -> line.startsWith("Opened with table run-test")),
					lines.toString());

			// Usage kept beside the prompt tried, naming it, and in the log group
			get(run, "/api/alive");
			String kept = Files.readString(directory.resolve("changes/change-2/0003.usage.jsonl"));
			assertTrue(kept.contains("\"change\":\"change-2\",\"prompt\":\"0003\""), kept);
			assertEquals(List.of(Map.of("prompt", "0003", "count(*)", "1")),
					query(run, "filter ispresent(usage) | stats count(*) by prompt"));

			// Describes itself for others
			String described = Files.readString(directory.resolve("work").resolve(LocalRun.RUN_FILE));
			assertTrue(described.contains("\"logGroup\":\"/aws/lambda/run-test-app\""), described);
			assertTrue(Files.readString(directory.resolve("work").resolve(LocalRun.CERTIFICATE_FILE))
					.startsWith("-----BEGIN CERTIFICATE-----"));
		}
		assertTrue(Files.notExists(directory.resolve("work").resolve(LocalRun.RUN_FILE)), "Gone once stopped");

		// The emulator starts empty, so the usage of the change and where it started is put back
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
