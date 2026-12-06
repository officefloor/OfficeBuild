package net.officefloor.build.mcp;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * <p>
 * A component's MCP server, started as a child process, with
 * <code>officebuild_mcp</code> as its client.
 * <p>
 * The child's questions for the person, such as a password or approving terms,
 * are passed through to the agent's client, so the person answers them as they
 * would the OfficeBuild server's own. Its progress is passed through too.
 *
 * @author Daniel Sagenschneider
 */
public class ChildServer implements ComponentServer {

	/**
	 * Longest a tool may take, as a build or tests can take many minutes.
	 */
	static final Duration TOOL_TIMEOUT = Duration.ofMinutes(60);

	private final String component;

	private final McpSyncClient client;

	private final List<McpSchema.Tool> tools;

	/**
	 * Exchange with the agent's client during the current call.
	 */
	private volatile McpSyncServerExchange exchange;

	/**
	 * Receives progress during the current call.
	 */
	private volatile Consumer<String> progress = (message) -> {
	};

	/**
	 * Starts the component's server.
	 *
	 * @param component {@link Components.Component}.
	 * @param json      {@link McpJsonMapper}.
	 * @return {@link ChildServer}.
	 */
	public static ChildServer start(Components.Component component, McpJsonMapper json) {
		return start(component.getName(), component.getCommand(), component.getArguments(), json);
	}

	/**
	 * Starts an MCP server by its command.
	 *
	 * @param name      Name, prefixing its tools.
	 * @param command   Command.
	 * @param arguments Arguments.
	 * @param json      {@link McpJsonMapper}.
	 * @return {@link ChildServer}.
	 */
	public static ChildServer start(String name, String command, List<String> arguments, McpJsonMapper json) {
		ServerParameters parameters = ServerParameters.builder(command).args(arguments).build();
		return new ChildServer(name, new StdioClientTransport(parameters, json));
	}

	private ChildServer(String component, StdioClientTransport transport) {
		this.component = component;
		transport.setStdErrorHandler((line) -> {
			// Its own logging, not for the agent
		});
		this.client = McpClient.sync(transport).requestTimeout(TOOL_TIMEOUT)
				.clientInfo(new McpSchema.Implementation("officebuild", "officebuild"))
				.capabilities(McpSchema.ClientCapabilities.builder().elicitation(true, true).build())
				.elicitation((request) -> this.ask(request)).urlElicitation((request) -> this.ask(request))
				.progressConsumer((notification) -> {
					if (notification.message() != null) {
						this.progress.accept(this.component + ": " + notification.message());
					}
				}).build();
		this.client.initialize();
		this.tools = List.copyOf(this.client.listTools().tools());
	}

	/**
	 * Passes the child's question for the person through to the agent's
	 * client, declining when it cannot ask them.
	 */
	private McpSchema.ElicitResult ask(McpSchema.ElicitRequest request) {
		McpSyncServerExchange current = this.exchange;
		McpSchema.ClientCapabilities capabilities = (current != null) ? current.getClientCapabilities() : null;
		McpSchema.ClientCapabilities.Elicitation elicitation = (capabilities != null) ? capabilities.elicitation()
				: null;
		boolean isUrl = request instanceof McpSchema.ElicitUrlRequest;
		if ((elicitation == null) || (isUrl ? (elicitation.url() == null) : (elicitation.form() == null))) {
			return McpSchema.ElicitResult.builder().message(McpSchema.ElicitResult.Action.DECLINE).build();
		}
		return current.createElicitation(request);
	}

	@Override
	public String getComponent() {
		return this.component;
	}

	@Override
	public List<McpSchema.Tool> getTools() {
		return this.tools;
	}

	@Override
	public synchronized McpSchema.CallToolResult call(String name, Map<String, Object> arguments,
			McpSyncServerExchange exchange, Consumer<String> progress) {
		this.exchange = exchange;
		this.progress = progress;
		try {
			return this.client.callTool(McpSchema.CallToolRequest.builder().name(name).arguments(arguments)
					.progressToken(this.component + ":" + name + ":" + System.nanoTime()).build());
		} finally {
			this.exchange = null;
			this.progress = (message) -> {
			};
		}
	}

	@Override
	public void close() {
		this.client.closeGracefully();
	}

}
