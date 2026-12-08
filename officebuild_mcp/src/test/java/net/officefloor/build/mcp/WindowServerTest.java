package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tests the {@link WindowServer}: what the AI may do in the application's
 * window.
 *
 * @author Daniel Sagenschneider
 */
public class WindowServerTest {

	private static final McpJsonMapper json = new JacksonMcpJsonMapper(JsonMapper.builder().build());

	/**
	 * Playwright's MCP server stood in for, answering each call as given.
	 */
	private static class StandIn implements ComponentServer {

		private final List<String> calls = new ArrayList<>();

		private String answer = "### Page\n- Page Title: Shop";

		/**
		 * Answers given first, in order, before {@link #answer}.
		 */
		private final List<String> first = new ArrayList<>();

		@Override
		public String getComponent() {
			return "playwright";
		}

		@Override
		public List<McpSchema.Tool> getTools() {
			List<McpSchema.Tool> tools = new ArrayList<>();
			for (String name : List.of("browser_snapshot", "browser_click", "browser_navigate", "browser_evaluate",
					"browser_run_code_unsafe", "browser_file_upload")) {
				tools.add(McpSchema.Tool.builder().name(name).description("Does " + name)
						.inputSchema(json, "{\"type\":\"object\",\"properties\":{}}").build());
			}
			return tools;
		}

		@Override
		public McpSchema.CallToolResult call(String name, Map<String, Object> arguments,
				McpSyncServerExchange exchange, Consumer<String> progress) {
			this.calls.add(name);
			String given = this.first.isEmpty() ? this.answer : this.first.remove(0);
			return McpSchema.CallToolResult.builder().addTextContent(given).build();
		}

		@Override
		public void close() {
		}
	}

	@Test
	public void offersOnlyTheChosenTools() {
		WindowServer window = new WindowServer(new StandIn());
		assertEquals(List.of("browser_snapshot", "browser_click", "browser_navigate"),
				window.getTools().stream().map(McpSchema.Tool::name).toList(), "Never running code in the page");
		List<String> named = OfficeBuildMcp.passThrough(window).stream().map((tool) -> tool.tool().name()).toList();
		assertEquals(List.of("window.browser_snapshot", "window.browser_click", "window.browser_navigate"), named);
		assertTrue(OfficeBuildMcp.passThrough(window).get(0).tool().description()
				.startsWith("In the application's window, which the person sees and uses: "));
	}

	@Test
	public void passesCallsOn() {
		StandIn playwright = new StandIn();
		McpSchema.CallToolResult result = new WindowServer(playwright).call("browser_snapshot", Map.of(), null,
				(message) -> {
				});
		assertEquals("### Page\n- Page Title: Shop", ComponentServer.text(result));
		assertEquals(List.of("browser_snapshot"), playwright.calls);
	}

	@Test
	public void refusesOtherTools() {
		StandIn playwright = new StandIn();
		McpSchema.CallToolResult result = new WindowServer(playwright).call("browser_evaluate", Map.of(), null,
				(message) -> {
				});
		assertTrue(result.isError());
		assertEquals(WindowServer.NOT_ALLOWED, ((Map<?, ?>) result.structuredContent()).get("status"));
		assertEquals(List.of(), playwright.calls);
	}

	@Test
	public void goesOnlyToThisComputer() {
		assertNull(WindowServer.checkAddress("https://localhost:8443/orders"));
		assertNull(WindowServer.checkAddress("http://127.0.0.1:8080/"));
		for (String address : List.of("https://example.com/", "file:///etc/passwd", "javascript:alert(1)",
				"https://localhost.example.com/", "not an address")) {
			assertFalse(WindowServer.checkAddress(address) == null, address);
		}
		StandIn playwright = new StandIn();
		McpSchema.CallToolResult result = new WindowServer(playwright).call("browser_navigate",
				Map.of("url", "https://example.com/"), null, (message) -> {
				});
		assertEquals(WindowServer.NOT_ALLOWED, ((Map<?, ?>) result.structuredContent()).get("status"));
		assertEquals(List.of(), playwright.calls);
	}

	@Test
	public void waitsForThePageOfAWindowOpenedAgain() {
		WindowServer.pageWaitMillis = 1;
		StandIn playwright = new StandIn();
		// No page chosen, then a snapshot chooses it, and the call is tried again
		playwright.first.addAll(List.of("### Error\nError: No open pages available.", "### Snapshot"));
		McpSchema.CallToolResult result = new WindowServer(playwright).call("browser_wait_for",
				Map.of("text", "Shop"), null, (message) -> {
				});
		assertEquals("### Page\n- Page Title: Shop", ComponentServer.text(result));
		assertEquals(List.of("browser_wait_for", "browser_snapshot", "browser_wait_for"), playwright.calls);

		// Only so long
		playwright.calls.clear();
		playwright.answer = "### Error\nError: No open pages available.";
		result = new WindowServer(playwright).call("browser_wait_for", Map.of("text", "Shop"), null, (message) -> {
		});
		assertEquals(WindowServer.PAGE_TRIES * 2 - 1, playwright.calls.size());
	}

	@Test
	public void windowNotOpen() {
		StandIn playwright = new StandIn();
		playwright.answer = "### Error\nError: connect ECONNREFUSED 127.0.0.1:9222";
		McpSchema.CallToolResult result = new WindowServer(playwright).call("browser_snapshot", Map.of(), null,
				(message) -> {
				});
		assertTrue(result.isError());
		assertEquals(WindowServer.WINDOW_NOT_OPEN, ((Map<?, ?>) result.structuredContent()).get("status"));
		assertEquals("The application's window is not open. Running the application opens it",
				ComponentServer.text(result));
	}

	@Test
	public void waitsForTheWindowWhileTheApplicationRuns() {
		long waited = WindowServer.openWaitMillis;
		WindowServer.openWaitMillis = 2_000;
		try {
			StandIn playwright = new StandIn();
			// The window opens a moment after the application answers
			playwright.first.addAll(List.of("Error: connect ECONNREFUSED 127.0.0.1:9222",
					"Error: connect ECONNREFUSED 127.0.0.1:9222"));
			List<String> said = new ArrayList<>();
			McpSchema.CallToolResult result = new WindowServer(playwright).whileRunning(() -> true)
					.call("browser_snapshot", Map.of(), null, said::add);
			assertFalse(Boolean.TRUE.equals(result.isError()), ComponentServer.text(result));
			assertEquals("### Page\n- Page Title: Shop", ComponentServer.text(result));
			assertEquals(List.of("Waiting for the application's window to open"), said);

			// Not running, so answered at once
			playwright.answer = "Error: connect ECONNREFUSED 127.0.0.1:9222";
			long started = System.nanoTime();
			result = new WindowServer(playwright).whileRunning(() -> false).call("browser_snapshot", Map.of(), null,
					(message) -> {
					});
			assertEquals(WindowServer.WINDOW_NOT_OPEN, ((Map<?, ?>) result.structuredContent()).get("status"));
			assertTrue(System.nanoTime() - started < 1_000_000_000L, "Not waited");

			// Running, but it never opens, so said once waited for
			result = new WindowServer(playwright).whileRunning(() -> true).call("browser_snapshot", Map.of(), null,
					(message) -> {
					});
			assertEquals(WindowServer.WINDOW_NOT_OPEN, ((Map<?, ?>) result.structuredContent()).get("status"));
		} finally {
			WindowServer.openWaitMillis = waited;
		}
	}

	@Test
	public void startsPlaywrightAttachedToTheWindow() {
		assertEquals(List.of("--cdp-endpoint", "http://127.0.0.1:9222", "--output-dir", "/tmp/window"),
				WindowServer.arguments("http://127.0.0.1:9222", Path.of("/tmp/window")));
	}

}
