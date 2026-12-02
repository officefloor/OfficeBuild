package net.officefloor.build.mcp;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import tools.jackson.databind.json.JsonMapper;

/**
 * <p>
 * The OfficeBuild MCP server: lets any AI agent build an OfficeCloud
 * application, deploy it to AWS, remove it and add its users, in the project
 * it is started in.
 * <p>
 * Runs on the person's machine, over standard input and output. Passwords are
 * typed by the person on a page of this server's own, never through the AI
 * model.
 *
 * @author Daniel Sagenschneider
 */
public class OfficeBuildMcp {

	/**
	 * What the agent is told about this server.
	 */
	static final String INSTRUCTIONS = "Builds, deploys to AWS, removes, and adds users to the OfficeCloud application"
			+ " in this project. Tell the person in plain words what each tool did. Never ask the person to say or type a"
			+ " password to you: tools needing one give a page on this computer for the person to type it on. Deploying"
			+ " can take 10 to 20 minutes the first time, while CloudFront starts, and removing about as long.";

	/**
	 * Starts the server, in the folder given or the current one.
	 *
	 * @param args Optional folder of the application's project.
	 * @throws Exception If fails to start.
	 */
	public static void main(String... args) throws Exception {
		Path folder = Path.of((args.length > 0) ? args[0] : "").toAbsolutePath();
		PasswordPage passwords = new PasswordPage();

		// The MCP servers of the application's components, coordinated
		McpJsonMapper json = jsonMapper();
		List<ComponentServer> components = new ArrayList<>();
		List<String> problems = new ArrayList<>();
		try {
			for (Components.Component component : Components.read(folder)) {
				try {
					components.add(ChildServer.start(component, json));
				} catch (Exception ex) {
					problems.add("The MCP server of " + component.getName() + " could not be started, with "
							+ component.getCommand() + ": " + ex.getMessage());
				}
			}
		} catch (Exception ex) {
			problems.add("Reading " + Components.SETTINGS_FILE + " failed: " + ex.getMessage());
		}
		Runtime.getRuntime().addShutdownHook(new Thread(() -> components.forEach(ComponentServer::close)));
		start(new OfficeBuildTools(folder, Maven.installed(), passwords, components, problems), components, System.in,
				System.out);
	}

	/**
	 * Starts the server on streams.
	 *
	 * @param tools  {@link OfficeBuildTools}.
	 * @param input  Requests from the agent.
	 * @param output Answers to the agent.
	 * @return {@link McpSyncServer}.
	 */
	static McpSyncServer start(OfficeBuildTools tools, List<ComponentServer> components, InputStream input,
			OutputStream output) {
		McpJsonMapper json = jsonMapper();
		List<SyncToolSpecification> specifications = new ArrayList<>(specifications(tools, json));
		specifications.add(tool(json, "check", "Check the application",
				"Builds every component and runs every test locally, against AWS Emulator, in a fixed order, stopping at"
						+ " the first failure. Use after each change, before trying or deploying it.",
				"{\"type\":\"object\",\"properties\":{\"properties\":{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"},"
						+ "\"description\":\"Build properties the application reads, given to Maven as -D\"}}}",
				(arguments, asker, progress, exchange) -> tools.check(strings(arguments.get("properties")), exchange,
						progress)));
		for (ComponentServer component : components) {
			specifications.addAll(passThrough(component));
		}
		return McpServer.sync(new StdioServerTransportProvider(json, input, output))
				.serverInfo("officebuild", version()).instructions(INSTRUCTIONS)
				.capabilities(McpSchema.ServerCapabilities.builder().tools(false).logging().build())
				.tools(specifications).build();
	}

	/**
	 * Passes a component's tools through to the agent, named by the component,
	 * leaving out the tools of the agreement, which only the fixed steps use.
	 */
	static List<SyncToolSpecification> passThrough(ComponentServer component) {
		List<SyncToolSpecification> specifications = new ArrayList<>();
		for (McpSchema.Tool tool : component.getTools()) {
			if (tool.name().startsWith("officecloud_")) {
				continue;
			}
			McpSchema.Tool named = McpSchema.Tool.builder().name(component.getComponent() + "." + tool.name())
					.title(tool.title()).description("For " + component.getComponent() + ": "
							+ ((tool.description() != null) ? tool.description() : tool.name()))
					.inputSchema(tool.inputSchema()).build();
			specifications.add(SyncToolSpecification.builder().tool(named).callHandler((exchange, request) -> {
				try {
					return component.call(tool.name(), (request.arguments() != null) ? request.arguments() : Map.of(),
							exchange, progress(exchange, request));
				} catch (Exception ex) {
					return CallToolResult.builder().addTextContent(component.getComponent() + " failed: " + ex.getMessage())
							.isError(true).build();
				}
			}).build());
		}
		return specifications;
	}

	private static McpJsonMapper jsonMapper() {
		return new JacksonMcpJsonMapper(JsonMapper.builder().build());
	}

	private static String version() {
		String version = OfficeBuildMcp.class.getPackage().getImplementationVersion();
		return (version != null) ? version : "development";
	}

	/**
	 * Describes the tools.
	 */
	static List<SyncToolSpecification> specifications(OfficeBuildTools tools, McpJsonMapper json) {
		String profile = "\"profile\":{\"type\":\"string\",\"description\":\"AWS profile to sign in with, such as from aws login. AWS's usual credentials when not given\"}";
		String properties = "\"properties\":{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"},\"description\":\"Build properties the application reads, given to Maven as -D\"}";
		return List.of(
				tool(json, "build", "Build the application",
						"Builds the application, as Maven install. Tests run only when asked, as they can take minutes.",
						"{\"type\":\"object\",\"properties\":{\"tests\":{\"type\":\"boolean\",\"description\":\"Whether to run the tests\"},"
								+ properties + "}}",
						(arguments, asker, progress, exchange) -> tools.build(Boolean.TRUE.equals(arguments.get("tests")),
								strings(arguments.get("properties")), progress)),
				tool(json, "deploy", "Deploy to AWS",
						"Deploys the application to AWS, building it first, and gives its address. With an administrator, also"
								+ " makes the application's first administrator while it has none: the person types its password"
								+ " on a page of this server, never to you.",
						"{\"type\":\"object\",\"properties\":{" + profile
								+ ",\"administrator\":{\"type\":\"string\",\"description\":\"User name of the first administrator to make, such as admin\"},"
								+ properties + "}}",
						(arguments, asker, progress, exchange) -> tools.deploy(string(arguments.get("profile")),
								string(arguments.get("administrator")), strings(arguments.get("properties")), asker,
								progress)),
				tool(json, "destroy", "Remove from AWS",
						"Removes the application from AWS: its stacks, data, files, users and secrets. Cannot be undone, so"
								+ " confirm with the person first.",
						"{\"type\":\"object\",\"properties\":{" + profile + "}}",
						(arguments, asker, progress, exchange) -> tools.destroy(string(arguments.get("profile")), progress)),
				tool(json, "add_user", "Add a user",
						"Adds a user to the deployed application, or sets a new password for one, with no email. The person"
								+ " types the password on a page of this server, never to you.",
						"{\"type\":\"object\",\"required\":[\"username\"],\"properties\":{\"username\":{\"type\":\"string\"},"
								+ "\"administrator\":{\"type\":\"boolean\",\"description\":\"Whether an administrator\"},"
								+ profile + "," + properties + "}}",
						(arguments, asker, progress, exchange) -> tools.addUser(string(arguments.get("username")),
								Boolean.TRUE.equals(arguments.get("administrator")), string(arguments.get("profile")),
								strings(arguments.get("properties")), asker, progress)));
	}

	/**
	 * Runs a tool.
	 */
	@FunctionalInterface
	interface Handler {
		OfficeBuildTools.Outcome handle(Map<String, Object> arguments, OfficeBuildTools.PersonAsker asker,
				Consumer<String> progress, McpSyncServerExchange exchange) throws Exception;
	}

	private static SyncToolSpecification tool(McpJsonMapper json, String name, String title, String description,
			String schema, Handler handler) {
		return SyncToolSpecification.builder()
				.tool(McpSchema.Tool.builder().name(name).title(title).description(description)
						.inputSchema(json, schema).build())
				.callHandler((exchange, request) -> call(handler, exchange, request)).build();
	}

	private static CallToolResult call(Handler handler, McpSyncServerExchange exchange, CallToolRequest request) {
		try {
			Map<String, Object> arguments = (request.arguments() != null) ? request.arguments() : Map.of();
			OfficeBuildTools.Outcome outcome = handler.handle(arguments, asker(exchange), progress(exchange, request),
					exchange);
			boolean isWaitingForPerson = outcome.getDetails().containsKey(OfficeBuildTools.PASSWORD_PAGE);
			CallToolResult.Builder result = CallToolResult.builder().addTextContent(outcome.getMessage())
					.isError(!outcome.isSuccess() && !isWaitingForPerson);
			if (!outcome.getDetails().isEmpty()) {
				result.structuredContent(new LinkedHashMap<>(outcome.getDetails()));
			}
			return result.build();
		} catch (Exception ex) {
			return CallToolResult.builder().addTextContent(String.valueOf(ex.getMessage())).isError(true).build();
		}
	}

	/**
	 * Shows the person the password page through the agent's client, when it
	 * can open addresses for the person, as MCP's URL mode of asking.
	 */
	private static OfficeBuildTools.PersonAsker asker(McpSyncServerExchange exchange) {
		return (request) -> {
			McpSchema.ClientCapabilities capabilities = (exchange != null) ? exchange.getClientCapabilities() : null;
			if ((capabilities == null) || (capabilities.elicitation() == null)
					|| (capabilities.elicitation().url() == null)) {
				return false;
			}
			McpSchema.ElicitResult result = exchange.createElicitation(new McpSchema.ElicitUrlRequest(
					"Type the password on this page on your computer. It goes straight to OfficeBuild, never to the AI.",
					request.getAddress().toString(), request.getId(), null));
			return result.action() == McpSchema.ElicitResult.Action.ACCEPT;
		};
	}

	/**
	 * Tells the agent's client what is being done, so a long deployment shows
	 * it is still going.
	 */
	private static Consumer<String> progress(McpSyncServerExchange exchange, CallToolRequest request) {
		Object token = request.progressToken();
		if ((exchange == null) || (token == null)) {
			return (message) -> {
			};
		}
		AtomicInteger step = new AtomicInteger();
		return (message) -> exchange.progressNotification(
				new McpSchema.ProgressNotification(token, step.incrementAndGet(), null, message));
	}

	private static String string(Object value) {
		return (value instanceof String) ? (String) value : null;
	}

	private static Map<String, String> strings(Object value) {
		Map<String, String> strings = new LinkedHashMap<>();
		if (value instanceof Map) {
			((Map<?, ?>) value).forEach((name, item) -> strings.put(String.valueOf(name), String.valueOf(item)));
		}
		return strings;
	}

}
