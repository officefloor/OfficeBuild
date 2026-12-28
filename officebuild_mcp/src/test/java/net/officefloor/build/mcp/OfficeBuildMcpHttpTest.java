package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * Tests {@link OfficeBuildMcp} over HTTP, as the AI container reaches it.
 *
 * @author Daniel Sagenschneider
 */
public class OfficeBuildMcpHttpTest {

	@Test
	public void agentListsToolsOverHttp(@TempDir Path folder) throws Exception {
		try (PasswordPage passwords = new PasswordPage();
				OfficeBuildMcp.HttpMcpServer server = OfficeBuildMcp.startHttp(
						new OfficeBuildTools(folder, (directory, arguments, environment, output) -> 0, passwords),
						List.of(), 0);
				McpSyncClient client = McpClient.sync(
						HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + server.getPort()).build())
						.build()) {
			client.initialize();
			List<String> names = client.listTools().tools().stream().map(McpSchema.Tool::name).toList();
			assertEquals(List.of("build", "run", "stop", "usage", "messages", "costs", "live_migrations", "list_components", "describe_component", "add_component", "provide", "component_values", "remove_component", "deploy", "add_user", "check", "request"), names);
		}
	}

}
