package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.modelcontextprotocol.server.McpSyncServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tests the {@link OfficeBuildMcp} server over MCP, as an agent talks to it.
 *
 * @author Daniel Sagenschneider
 */
public class OfficeBuildMcpTest {

	private static final ObjectMapper mapper = new ObjectMapper();

	@Test
	public void agentListsAndCallsTools(@TempDir Path folder) throws Exception {
		ProjectTest.backAndFront(folder);
		PipedOutputStream toServer = new PipedOutputStream();
		PipedInputStream serverInput = new PipedInputStream(toServer, 1 << 16);
		PipedInputStream fromServer = new PipedInputStream(1 << 16);
		PipedOutputStream serverOutput = new PipedOutputStream(fromServer);
		List<List<String>> runs = new ArrayList<>();
		try (PasswordPage passwords = new PasswordPage()) {
			McpSyncServer server = OfficeBuildMcp.start(new OfficeBuildTools(folder, (directory, arguments, environment,
					output) -> {
				runs.add(arguments);
				output.accept("[INFO] BUILD SUCCESS");
				return 0;
			}, passwords), List.of(), serverInput, serverOutput);
			try {
				BufferedReader answers = new BufferedReader(new InputStreamReader(fromServer, StandardCharsets.UTF_8));

				// Agent starts the session
				send(toServer, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
						+ "\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}");
				JsonNode initialised = read(answers, 1);
				assertEquals("officebuild", initialised.path("result").path("serverInfo").path("name").asString());
				assertTrue(initialised.path("result").path("instructions").asString().contains("Never ask the person"));
				send(toServer, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

				// The tools
				send(toServer, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
				List<String> names = new ArrayList<>();
				read(answers, 2).path("result").path("tools").forEach((tool) -> names.add(tool.path("name").asString()));
				assertEquals(List.of("build", "run", "stop", "usage", "messages", "costs", "live_migrations", "list_components", "describe_component", "add_component", "provide", "component_values", "remove_component", "deploy", "add_user", "check", "request"), names);

				// Calls one
				send(toServer, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"build\","
						+ "\"arguments\":{\"tests\":false}}}");
				JsonNode built = read(answers, 3).path("result");
				assertEquals("Built shop", built.path("content").get(0).path("text").asString());
				assertEquals(false, built.path("isError").asBoolean());
				assertEquals(List.of("-B", "install", "-DskipTests"), runs.get(0));

				// Waiting for the person to type a password is not an error
				send(toServer, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"add_user\","
						+ "\"arguments\":{\"username\":\"tester\"}}}");
				JsonNode waiting = read(answers, 4).path("result");
				assertEquals(false, waiting.path("isError").asBoolean());
				assertTrue(waiting.path("structuredContent").path("passwordPage").asString().startsWith("http://127.0.0.1:"));
				assertEquals(1, runs.size(), "Nothing run until the password is typed");
			} finally {
				server.closeGracefully();
			}
		}
	}

	@Test
	public void withoutAwsLeavesOutDeploying(@TempDir Path folder) throws Exception {
		ProjectTest.backAndFront(folder);
		try (PasswordPage passwords = new PasswordPage()) {
			OfficeBuildTools tools = new OfficeBuildTools(folder, (directory, arguments, environment, output) -> 0,
					passwords);
			List<String> all = OfficeBuildMcp.specifications(tools, List.of(), OfficeBuildMcp.jsonMapper())
					.stream().map((specification) -> specification.tool().name()).toList();
			assertTrue(all.containsAll(List.of("deploy", "add_user")), "A developer deploys: " + all);
			assertFalse(all.contains("destroy"), "Never offered to the AI: " + all);

			tools.withoutAws(true);
			List<String> without = OfficeBuildMcp.specifications(tools, List.of(), OfficeBuildMcp.jsonMapper())
					.stream().map((specification) -> specification.tool().name()).toList();
			assertTrue(without.stream().noneMatch(OfficeBuildMcp.AWS_TOOLS::contains),
					"OfficeAssistant deploys, never the AI: " + without);
			assertTrue(without.containsAll(List.of("build", "run", "check")), "All else offered: " + without);
		}
	}

	@Test
	public void prototypingRunsNoTests(@TempDir Path folder) throws Exception {
		ProjectTest.backAndFront(folder);
		PipedOutputStream toServer = new PipedOutputStream();
		PipedInputStream serverInput = new PipedInputStream(toServer, 1 << 16);
		PipedInputStream fromServer = new PipedInputStream(1 << 16);
		PipedOutputStream serverOutput = new PipedOutputStream(fromServer);
		List<List<String>> runs = new ArrayList<>();
		try (PasswordPage passwords = new PasswordPage()) {
			McpSyncServer server = OfficeBuildMcp.start(new OfficeBuildTools(folder, (directory, arguments, environment,
					output) -> {
				runs.add(arguments);
				output.accept("[INFO] BUILD SUCCESS");
				return 0;
			}, passwords).prototyping(true), List.of(), serverInput, serverOutput);
			try {
				BufferedReader answers = new BufferedReader(new InputStreamReader(fromServer, StandardCharsets.UTF_8));
				send(toServer, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
						+ "\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}");
				read(answers, 1);
				send(toServer, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

				// No check or request, and build offers no tests
				send(toServer, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
				List<String> names = new ArrayList<>();
				JsonNode build = null;
				for (JsonNode tool : read(answers, 2).path("result").path("tools")) {
					names.add(tool.path("name").asString());
					if ("build".equals(tool.path("name").asString())) {
						build = tool;
					}
				}
				assertEquals(List.of("build", "run", "stop", "usage", "messages", "costs", "live_migrations", "list_components", "describe_component",
						"add_component", "provide", "component_values", "remove_component", "deploy", "add_user"), names);
				assertTrue(build.path("inputSchema").path("properties").path("tests").isMissingNode(),
						build.toString());

				// Asked for the tests anyway, they are not run
				send(toServer, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"build\","
						+ "\"arguments\":{\"tests\":true}}}");
				JsonNode built = read(answers, 3).path("result");
				assertEquals("Built shop", built.path("content").get(0).path("text").asString());
				assertEquals(List.of("-B", "install", "-DskipTests"), runs.get(0));

				// Nor is check
				send(toServer, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"check\","
						+ "\"arguments\":{}}}");
				JsonNode check = read(answers, 4);
				assertTrue(check.has("error") || check.path("result").path("isError").asBoolean(), check.toString());
				assertEquals(1, runs.size(), "Nothing more built");
			} finally {
				server.closeGracefully();
			}
		}
	}

	@Test
	public void releasingBuildsWithTests() throws Exception {
		List<List<String>> runs = new ArrayList<>();
		Path folder = java.nio.file.Files.createTempDirectory("releasing");
		ProjectTest.backAndFront(folder);
		try (PasswordPage passwords = new PasswordPage()) {
			OfficeBuildTools tools = new OfficeBuildTools(folder, (directory, arguments, environment, output) -> {
				runs.add(arguments);
				output.accept("[INFO] BUILD SUCCESS");
				return 0;
			}, passwords);
			assertEquals("Built shop, with its tests passing", tools.build(true, java.util.Map.of(), (line) -> {
			}).getMessage());
			assertEquals(List.of("-B", "install"), runs.get(0));
			tools.prototyping(true);
			assertEquals("Built shop", tools.build(true, java.util.Map.of(), (line) -> {
			}).getMessage());
			assertEquals(List.of("-B", "install", "-DskipTests"), runs.get(1));
		}
	}

	private static void send(OutputStream output, String message) throws Exception {
		output.write((message + "\n").getBytes(StandardCharsets.UTF_8));
		output.flush();
	}

	private static JsonNode read(BufferedReader answers, int id) throws Exception {
		for (String line = answers.readLine(); line != null; line = answers.readLine()) {
			JsonNode message = mapper.readTree(line);
			if (message.path("id").asInt(-1) == id) {
				return message;
			}
		}
		throw new IllegalStateException("No answer to " + id);
	}

}
