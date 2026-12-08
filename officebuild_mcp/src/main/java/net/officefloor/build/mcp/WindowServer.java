package net.officefloor.build.mcp;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * <p>
 * The window where the person tries the application, which the AI sees and
 * works a little through Playwright's MCP server, attached to the window's
 * browser at its remote debugging address.
 * <p>
 * Only the tools in {@link #TOOLS} are offered, named
 * <code>window.&lt;tool&gt;</code>. None runs code in the page.
 * <code>browser_navigate</code> goes only to this computer, where the
 * application runs. While there is no window, each answers
 * {@link #WINDOW_NOT_OPEN}.
 *
 * @author Daniel Sagenschneider
 */
public class WindowServer implements ComponentServer {

	/**
	 * Name, prefixing its tools.
	 */
	public static final String NAME = "window";

	/**
	 * Command starting Playwright's MCP server, as installed in OfficeAssistant's
	 * image.
	 */
	public static final String COMMAND = "playwright-mcp";

	/**
	 * Tools offered: seeing the page, and acting on it a little.
	 */
	public static final List<String> TOOLS = List.of("browser_snapshot", "browser_click", "browser_type",
			"browser_fill_form", "browser_select_option", "browser_press_key", "browser_wait_for",
			"browser_navigate", "browser_navigate_back", "browser_console_messages");

	/**
	 * Status while there is no window.
	 */
	public static final String WINDOW_NOT_OPEN = "window_not_open";

	/**
	 * Status of going to an address not on this computer.
	 */
	public static final String NOT_ALLOWED = "not_allowed";

	/**
	 * Hosts <code>browser_navigate</code> may go to: this computer.
	 */
	private static final List<String> HOSTS = List.of("localhost", "127.0.0.1");

	/**
	 * Most times a call is tried again while Playwright, just attached to a
	 * window that opened again, has no page chosen. Some of its tools, such as
	 * <code>browser_wait_for</code>, use only a page already chosen, while a
	 * snapshot chooses the window's page, so one is taken before each try.
	 */
	static final int PAGE_TRIES = 10;

	/**
	 * Time between those tries.
	 */
	static long pageWaitMillis = 200;

	/**
	 * Longest waited for the window to open while the application runs, as it
	 * opens a moment after the application answers.
	 */
	static long openWaitMillis = 20_000;

	/**
	 * Indicates whether the application runs, so its window is opening.
	 */
	private volatile BooleanSupplier isRunning = () -> false;

	private final ComponentServer playwright;

	private final List<McpSchema.Tool> tools;

	/**
	 * Starts Playwright's MCP server attached to the window's browser.
	 *
	 * @param address Remote debugging address of the window's browser, such as
	 *                <code>http://127.0.0.1:9222</code>.
	 * @param json    {@link McpJsonMapper}.
	 * @return {@link WindowServer}.
	 * @throws Exception If fails to start.
	 */
	public static WindowServer start(String address, McpJsonMapper json) throws Exception {
		Path output = Files.createTempDirectory("officebuild-window-");
		return new WindowServer(ChildServer.start(NAME, COMMAND, arguments(address, output), json));
	}

	/**
	 * Obtains the arguments starting Playwright's MCP server.
	 *
	 * @param address Remote debugging address of the window's browser.
	 * @param output  Folder for what it writes, such as large snapshots.
	 * @return Arguments.
	 */
	static List<String> arguments(String address, Path output) {
		return List.of("--cdp-endpoint", address, "--output-dir", output.toString());
	}

	/**
	 * Instantiate.
	 *
	 * @param playwright Playwright's MCP server.
	 */
	WindowServer(ComponentServer playwright) {
		this.playwright = playwright;
		List<McpSchema.Tool> offered = new ArrayList<>();
		for (McpSchema.Tool tool : playwright.getTools()) {
			if (TOOLS.contains(tool.name())) {
				offered.add(tool);
			}
		}
		this.tools = List.copyOf(offered);
	}

	/**
	 * Checks an address <code>browser_navigate</code> is to go to.
	 *
	 * @param url Address.
	 * @return <code>null</code> if allowed, otherwise what is wrong.
	 */
	static String checkAddress(Object url) {
		try {
			URI address = URI.create(String.valueOf(url));
			if (List.of("http", "https").contains(address.getScheme()) && HOSTS.contains(address.getHost())) {
				return null;
			}
		} catch (IllegalArgumentException ex) {
			// Not an address
		}
		return "The window only goes to the application on this computer, such as https://localhost:8443/";
	}

	private static McpSchema.CallToolResult failure(String status, String message) {
		return McpSchema.CallToolResult.builder().addTextContent(message).isError(true)
				.structuredContent(Map.of("status", status, "message", message)).build();
	}

	/*
	 * ==================== ComponentServer ======================
	 */

	@Override
	public String getComponent() {
		return NAME;
	}

	@Override
	public String getPurpose() {
		return "In the application's window, which the person sees and uses";
	}

	@Override
	public List<McpSchema.Tool> getTools() {
		return this.tools;
	}

	/**
	 * Specifies how to tell whether the application runs, so a call waits for
	 * its window to open.
	 *
	 * @param isRunning Indicates whether the application runs.
	 * @return <code>this</code>.
	 */
	public WindowServer whileRunning(BooleanSupplier isRunning) {
		this.isRunning = isRunning;
		return this;
	}

	@Override
	public McpSchema.CallToolResult call(String name, Map<String, Object> arguments, McpSyncServerExchange exchange,
			Consumer<String> progress) {
		McpSchema.CallToolResult result = this.callOnce(name, arguments, exchange, progress);
		if (isNotOpen(result) && this.isRunning.getAsBoolean()) {
			// Running, so its window opens a moment after it answers
			progress.accept("Waiting for the application's window to open");
			long until = System.nanoTime() + (openWaitMillis * 1_000_000);
			while (isNotOpen(result) && (System.nanoTime() < until) && this.isRunning.getAsBoolean()) {
				try {
					Thread.sleep(Math.min(500, openWaitMillis));
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					break;
				}
				result = this.callOnce(name, arguments, exchange, progress);
			}
		}
		return result;
	}

	private static boolean isNotOpen(McpSchema.CallToolResult result) {
		return Boolean.TRUE.equals(result.isError()) && (result.structuredContent() instanceof Map<?, ?> details)
				&& WINDOW_NOT_OPEN.equals(details.get("status"));
	}

	/**
	 * Calls the tool once.
	 */
	private McpSchema.CallToolResult callOnce(String name, Map<String, Object> arguments,
			McpSyncServerExchange exchange, Consumer<String> progress) {
		if (!TOOLS.contains(name)) {
			return failure(NOT_ALLOWED, "The window has no tool " + name);
		}
		if ("browser_navigate".equals(name)) {
			String problem = checkAddress(arguments.get("url"));
			if (problem != null) {
				return failure(NOT_ALLOWED, problem);
			}
		}
		McpSchema.CallToolResult result = this.playwright.call(name, arguments, exchange, progress);
		String text = ComponentServer.text(result);
		for (int tries = 1; (tries < PAGE_TRIES) && text.contains("No open pages available"); tries++) {
			// Attached afresh to a window opened again, so choose its page
			try {
				Thread.sleep(pageWaitMillis);
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				break;
			}
			this.playwright.call("browser_snapshot", Map.of(), exchange, progress);
			result = this.playwright.call(name, arguments, exchange, progress);
			text = ComponentServer.text(result);
		}
		if (text.contains("ECONNREFUSED") || text.contains("retrieving websocket url")) {
			return failure(WINDOW_NOT_OPEN, "The application's window is not open. Running the application opens it");
		}
		return result;
	}

	@Override
	public void close() {
		this.playwright.close();
	}

}
