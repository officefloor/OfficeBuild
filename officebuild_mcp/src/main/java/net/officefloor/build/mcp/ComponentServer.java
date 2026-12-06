package net.officefloor.build.mcp;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * <p>
 * The MCP server of one of the application's components, such as a front end,
 * which <code>officebuild_mcp</code> coordinates.
 * <p>
 * Every component's server keeps one agreement: a tool
 * {@link #BUILD_TOOL} building it for deploying, and optionally a tool
 * {@link #TEST_TOOL} running its tests. Its other tools are passed through to
 * the agent, named by the component.
 *
 * @author Daniel Sagenschneider
 */
public interface ComponentServer extends AutoCloseable {

	/**
	 * Tool building the component for deploying, saying where the result is.
	 */
	String BUILD_TOOL = "officecloud_build";

	/**
	 * Tool running the component's tests.
	 */
	String TEST_TOOL = "officecloud_test";

	/**
	 * Obtains the name of the component.
	 *
	 * @return Name.
	 */
	String getComponent();

	/**
	 * Obtains the tools of the server.
	 *
	 * @return {@link McpSchema.Tool} instances.
	 */
	List<McpSchema.Tool> getTools();

	/**
	 * Obtains what its tools are for, starting each tool's description.
	 *
	 * @return Purpose, such as <code>For web</code>.
	 */
	default String getPurpose() {
		return "For " + this.getComponent();
	}

	/**
	 * Indicates whether the server has a tool.
	 *
	 * @param name Name of the tool.
	 * @return <code>true</code> if it has the tool.
	 */
	default boolean hasTool(String name) {
		return this.getTools().stream().anyMatch((tool) -> tool.name().equals(name));
	}

	/**
	 * Calls a tool.
	 *
	 * @param name      Name of the tool.
	 * @param arguments Arguments.
	 * @param exchange  Exchange with the agent's client, through which the
	 *                  server's questions for the person are passed, or
	 *                  <code>null</code> if none.
	 * @param progress  Receives what the server is doing.
	 * @return {@link McpSchema.CallToolResult}.
	 */
	McpSchema.CallToolResult call(String name, Map<String, Object> arguments, McpSyncServerExchange exchange,
			Consumer<String> progress);

	/**
	 * Stops the server.
	 */
	@Override
	void close();

	/**
	 * Obtains the text of a result, for telling the person.
	 *
	 * @param result {@link McpSchema.CallToolResult}.
	 * @return Text.
	 */
	static String text(McpSchema.CallToolResult result) {
		StringBuilder text = new StringBuilder();
		if (result.content() != null) {
			for (McpSchema.Content content : result.content()) {
				if (content instanceof McpSchema.TextContent) {
					if (text.length() > 0) {
						text.append("\n");
					}
					text.append(((McpSchema.TextContent) content).text());
				}
			}
		}
		return text.toString();
	}

}
