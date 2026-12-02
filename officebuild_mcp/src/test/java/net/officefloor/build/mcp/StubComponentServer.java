package net.officefloor.build.mcp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.json.JsonMapper;

/**
 * A component's MCP server stood in for, run as a child process. Records each
 * call in <code>calls.txt</code> of its folder, and fails building when its
 * folder has a file <code>fail-build</code>.
 *
 * @author Daniel Sagenschneider
 */
public class StubComponentServer {

	public static void main(String... args) throws Exception {
		Path folder = Path.of(args[0]);
		McpJsonMapper json = new JacksonMcpJsonMapper(JsonMapper.builder().build());
		McpServer.sync(new StdioServerTransportProvider(json))
				.serverInfo("stub", "1").capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
				.tools(tool(json, folder, ComponentServer.BUILD_TOOL, "Built into dist"),
						tool(json, folder, ComponentServer.TEST_TOOL, "Tests passed"),
						tool(json, folder, "greet", "Hello from the component"))
				.build();
		Thread.currentThread().join(); // served until stopped
	}

	private static SyncToolSpecification tool(McpJsonMapper json, Path folder, String name, String answer) {
		return SyncToolSpecification.builder()
				.tool(McpSchema.Tool.builder().name(name).description("Stub " + name)
						.inputSchema(json, "{\"type\":\"object\",\"properties\":{}}").build())
				.callHandler((exchange, request) -> {
					try {
						Files.writeString(folder.resolve("calls.txt"), name + "\n", StandardOpenOption.CREATE,
								StandardOpenOption.APPEND);
					} catch (Exception ex) {
						throw new IllegalStateException(ex);
					}
					if (request.progressToken() != null) {
						exchange.progressNotification(
								new McpSchema.ProgressNotification(request.progressToken(), 1, null, "working on " + name));
					}
					boolean isFailing = ComponentServer.BUILD_TOOL.equals(name)
							&& Files.exists(folder.resolve("fail-build"));
					return McpSchema.CallToolResult.builder()
							.addTextContent(isFailing ? "src/App.tsx: Unexpected token" : answer).isError(isFailing)
							.build();
				}).build();
	}

}
