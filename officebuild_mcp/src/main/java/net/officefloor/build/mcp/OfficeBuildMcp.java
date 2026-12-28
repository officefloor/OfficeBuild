package net.officefloor.build.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpStreamableServerTransportProvider;
import tools.jackson.databind.json.JsonMapper;

/**
 * <p>
 * The OfficeBuild MCP server: lets any AI agent build an OfficeCloud
 * application, deploy it to AWS, remove it and add its users, in the project
 * it is started in.
 * <p>
 * Runs on the person's machine, over standard input and output for development,
 * or over HTTP on the Docker network for OfficeAssistant's AI container. Passwords are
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
	 * <p>
	 * By default it talks over standard input and output. With
	 * <code>--http PORT</code> it listens on that port instead, so the AI
	 * container reaches it over the Docker network at
	 * <code>http://officeassistant:PORT/mcp</code>.
	 *
	 * @param args <code>--http PORT</code> to listen over HTTP,
	 *             <code>--window ADDRESS</code> to offer the tools of the
	 *             window at that remote debugging address,
	 *             <code>--requests FILE</code> to record each request the
	 *             application answers while run, <code>--tests FOLDER</code>
	 *             to write how far the tests have got as they run, as
	 *             {@link TestProgress}, <code>--prototyping</code> to
	 *             serve prototyping, where tests never run and
	 *             <code>check</code> is not offered, <code>--without-aws</code>
	 *             to leave out the tools that reach AWS, as OfficeAssistant
	 *             deploys itself, <code>--costs FILE</code> to give the
	 *             costs <code>officebuild:costs</code> keeps in that file,
	 *             <code>--history FILE</code> to give the migrations that are
	 *             live, as OfficeAssistant read them from AWS for the release,
	 *             in place of <code>live.json</code> on <code>main</code>,
	 *             then the optional folder of
	 *             the application's project.
	 * @throws Exception If fails to start.
	 */
	public static void main(String... args) throws Exception {
		Integer httpPort = null;
		String window = null;
		Path requests = null;
		boolean prototyping = false;
		boolean withoutAws = false;
		Path tests = null;
		Path costs = null;
		Path history = null;
		Path givenFolder = null;
		for (int i = 0; i < args.length; i++) {
			String argument = args[i];
			if ("--http".equals(argument)) {
				if ((i + 1) >= args.length) {
					throw new IllegalArgumentException("--http needs the port to listen on");
				}
				httpPort = port(args[++i]);
			} else if (argument.startsWith("--http=")) {
				httpPort = port(argument.substring("--http=".length()));
			} else if ("--window".equals(argument)) {
				if ((i + 1) >= args.length) {
					throw new IllegalArgumentException("--window needs the remote debugging address of the window's browser");
				}
				window = args[++i];
			} else if (argument.startsWith("--window=")) {
				window = argument.substring("--window=".length());
			} else if ("--prototyping".equals(argument)) {
				prototyping = true;
			} else if ("--without-aws".equals(argument)) {
				withoutAws = true;
			} else if ("--requests".equals(argument)) {
				if ((i + 1) >= args.length) {
					throw new IllegalArgumentException("--requests needs the file to record the requests in");
				}
				requests = Path.of(args[++i]);
			} else if (argument.startsWith("--requests=")) {
				requests = Path.of(argument.substring("--requests=".length()));
			} else if ("--tests".equals(argument)) {
				if ((i + 1) >= args.length) {
					throw new IllegalArgumentException("--tests needs the folder to write how far the tests have got");
				}
				tests = Path.of(args[++i]);
			} else if (argument.startsWith("--tests=")) {
				tests = Path.of(argument.substring("--tests=".length()));
			} else if ("--costs".equals(argument)) {
				if ((i + 1) >= args.length) {
					throw new IllegalArgumentException("--costs needs the file officebuild:costs keeps the costs in");
				}
				costs = Path.of(args[++i]);
			} else if (argument.startsWith("--costs=")) {
				costs = Path.of(argument.substring("--costs=".length()));
			} else if ("--history".equals(argument)) {
				if ((i + 1) >= args.length) {
					throw new IllegalArgumentException("--history needs the file keeping the migrations that are live");
				}
				history = Path.of(args[++i]);
			} else if (argument.startsWith("--history=")) {
				history = Path.of(argument.substring("--history=".length()));
			} else if (argument.startsWith("-")) {
				throw new IllegalArgumentException("Unknown option " + argument);
			} else if (givenFolder != null) {
				throw new IllegalArgumentException("Only one application folder can be given");
			} else {
				givenFolder = Path.of(argument);
			}
		}
		Path folder = ((givenFolder != null) ? givenFolder : Path.of("")).toAbsolutePath();
		PasswordPage passwords = new PasswordPage();

		// The MCP servers of the application's components, coordinated
		McpJsonMapper json = jsonMapper();
		List<String> problems = new ArrayList<>();
		List<ComponentServer> components = startComponents(folder, json, problems);

		// The window where the person tries the application, which the AI sees and
		// works, though it is no component to build
		List<ComponentServer> passed = new ArrayList<>(components);
		WindowServer windowServer = null;
		if (window != null) {
			try {
				windowServer = WindowServer.start(window, json);
				passed.add(windowServer);
			} catch (Exception ex) {
				problems.add("The window's MCP server could not be started, with " + WindowServer.COMMAND + ": "
						+ ex.getMessage());
			}
		}
		OfficeBuildTools tools = new OfficeBuildTools(folder, Maven.installed(), passwords, components, problems,
				(other, otherProblems) -> startComponents(other, json, otherProblems)).recordRequests(requests).prototyping(prototyping)
				.withoutAws(withoutAws).costsFile(costs).historyFile(history);
		if (tests != null) {
			try {
				tools.testProgress(new TestProgress(tests), TestProgress.CHANGE);
			} catch (java.io.IOException ex) {
				System.err.println("How far the tests have got can not be shown, as " + tests + " could not be written");
			}
		}
		if (windowServer != null) {
			// Once run, its window opens on it, so the AI waits for it
			windowServer.whileRunning(tools::isRunning);
		}
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			try {
				tools.stop(); // the application running locally stops with this server
			} catch (InterruptedException ex) {
				// Stopping anyway
			}
		}));
		if (httpPort != null) {
			HttpMcpServer server = startHttp(tools, passed, httpPort.intValue());
			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				server.close();
				passed.forEach(ComponentServer::close);
			}));
			server.await();
		} else {
			Runtime.getRuntime().addShutdownHook(new Thread(() -> passed.forEach(ComponentServer::close)));
			start(tools, passed, System.in, System.out);
		}
	}

	/**
	 * Starts the MCP servers of the components of a project.
	 *
	 * @param folder   Folder of the project.
	 * @param json     {@link McpJsonMapper}.
	 * @param problems Receives the components whose servers could not be
	 *                 started.
	 * @return {@link ComponentServer} instances, in the order to build them.
	 */
	static List<ComponentServer> startComponents(Path folder, McpJsonMapper json, List<String> problems) {
		List<ComponentServer> components = new ArrayList<>();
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
		return components;
	}

	/**
	 * Reads a port to listen on.
	 */
	private static int port(String value) {
		int port = Integer.parseInt(value);
		if ((port < 1) || (port > 65535)) {
			throw new IllegalArgumentException("Port must be between 1 and 65535: " + value);
		}
		return port;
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
		return McpServer.sync(new StdioServerTransportProvider(json, input, output))
				.serverInfo("officebuild", version()).instructions(INSTRUCTIONS)
				.capabilities(McpSchema.ServerCapabilities.builder().tools(false).logging().build())
				.tools(specifications(tools, components, json)).build();
	}

	/**
	 * Starts the server for the HTTP transport.
	 *
	 * @param transport Transport listening on the Docker network.
	 * @param tools     {@link OfficeBuildTools}.
	 * @return {@link McpSyncServer}.
	 */
	static McpSyncServer start(McpStreamableServerTransportProvider transport, OfficeBuildTools tools,
			List<ComponentServer> components) {
		McpJsonMapper json = jsonMapper();
		return McpServer.sync(transport).serverInfo("officebuild", version()).instructions(INSTRUCTIONS)
				.capabilities(McpSchema.ServerCapabilities.builder().tools(false).logging().build())
				.tools(specifications(tools, components, json)).build();
	}

	/**
	 * Describes every tool of the server.
	 *
	 * @param tools      {@link OfficeBuildTools}.
	 * @param components Component servers whose tools are passed through.
	 * @param json       {@link McpJsonMapper}.
	 * @return {@link SyncToolSpecification} instances.
	 */
	static List<SyncToolSpecification> specifications(OfficeBuildTools tools, List<ComponentServer> components,
			McpJsonMapper json) {
		List<SyncToolSpecification> specifications = new ArrayList<>(specifications(tools, json));
		if (tools.isWithoutAws()) {
			specifications.removeIf((specification) -> AWS_TOOLS.contains(specification.tool().name()));
		}
		if (!tools.isPrototyping()) {
			specifications.add(check(tools, json));
			specifications.add(request(tools, json));
		}
		for (ComponentServer component : components) {
			specifications.addAll(passThrough(component));
		}
		return specifications;
	}

	/**
	 * Tools that reach AWS, left out with <code>--without-aws</code>.
	 */
	static final List<String> AWS_TOOLS = List.of("deploy", "add_user");

	/**
	 * Describes the <code>request</code> tool, offered only while releasing, to
	 * attack the application running locally.
	 */
	private static SyncToolSpecification request(OfficeBuildTools tools, McpJsonMapper json) {
		return tool(json, "request", "Send a request to the application",
				"Sends one request to the application run started on this computer, and nowhere else, to attack it"
						+ " as a person trying to break in would. Give as: signed_out, or the name of a seed user in"
						+ " seed/users, who is signed in for you and keeps their session, to attack the endpoints with"
						+ " that user's session. To attack the sign in itself, send to it as signed_out, with the names"
						+ " and passwords in seed/users. Each request the application answers is recorded with who made"
						+ " it. A body is sent with its SHA 256 in x-amz-content-sha256, as the application needs,"
						+ " unless you give that header yourself. A DELETE with a body is refused with 403 before it"
						+ " reaches the endpoint, as on AWS, so attack a DELETE without one. Gives a fixed status: answered with the answer's code,"
						+ " headers and body, the values of cookies it sets kept for you, or not_running, not_allowed,"
						+ " unknown_user, no_sign_in, not_signed_in or failed, with a message.",
				"{\"type\":\"object\",\"required\":[\"path\",\"as\"],\"properties\":{"
						+ "\"method\":{\"type\":\"string\",\"enum\":[\"GET\",\"POST\",\"PUT\",\"PATCH\",\"DELETE\",\"HEAD\",\"OPTIONS\"],"
						+ "\"description\":\"Method. Default GET\"},"
						+ "\"path\":{\"type\":\"string\",\"description\":\"Path, with any query, such as /api/orders/1?full=true\"},"
						+ "\"headers\":{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"},\"description\":\"Headers\"},"
						+ "\"body\":{\"type\":\"string\",\"description\":\"Body, such as JSON\"},"
						+ "\"as\":{\"type\":\"string\",\"description\":\"signed_out, or a seed user's name\"}}}",
				(arguments, asker, progress, exchange) -> tools.request(string(arguments.get("method")),
						string(arguments.get("path")), strings(arguments.get("headers")), string(arguments.get("body")),
						string(arguments.get("as"))));
	}

	/**
	 * Describes the <code>check</code> tool, offered only while releasing.
	 */
	private static SyncToolSpecification check(OfficeBuildTools tools, McpJsonMapper json) {
		return tool(json, "check", "Check the application",
				"Builds every component and runs every test locally, against AWS Emulator, in a fixed order, stopping at"
						+ " the first failure. Then checks the quality of the code with OfficeBuild's rules, formatting"
						+ " the front end first. The rules can not be changed or turned off, so fix each problem it gives."
						+ " Use after each change, before trying or deploying it."
						+ " Gives a fixed status: checked, check_failed with a message, or quality_failed when the tests"
						+ " passed but the quality of the code did not. Given quality false, the quality is not checked."
						+ " With the quality, it also runs security tools, answering security: their findings, each with"
						+ " its severity, and never holding a secret."
						+ " Given since, a commit, it also measures how many of the lines changed since then the tests ran,"
						+ " for the back end and the front end each, as coverage."
						+ " Given before, a commit, it checks the tests as they are now against that commit's code instead,"
						+ " in a folder of its own, so shows whether they test what changed since: checked means every"
						+ " test passed there, so they test none of it. not_checked means that code could not be made.",
				"{\"type\":\"object\",\"properties\":{\"properties\":{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"},"
						+ "\"description\":\"Build properties the application reads, given to Maven as -D\"},"
						+ "\"quality\":{\"type\":\"boolean\",\"description\":\"Whether to check the quality of the code once"
						+ " the tests pass. Default true\"},"
						+ "\"since\":{\"type\":\"string\",\"description\":\"Commit the lines changed since are measured\"},"
						+ "\"before\":{\"type\":\"string\",\"description\":\"Commit whose code to check the tests against\"}}}",
				(arguments, asker, progress, exchange) -> (arguments.get("before") == null)
						? tools.check(!Boolean.FALSE.equals(arguments.get("quality")),
								(arguments.get("since") == null) ? null : String.valueOf(arguments.get("since")),
								strings(arguments.get("properties")), exchange, progress)
						: tools.checkBefore(String.valueOf(arguments.get("before")), strings(arguments.get("properties")),
								exchange, progress));
	}

	/**
	 * Starts the server over HTTP, listening on the port.
	 *
	 * @param tools      {@link OfficeBuildTools}.
	 * @param components Component servers whose tools are passed through.
	 * @param port       Port to listen on, or <code>0</code> for one chosen by
	 *                   the operating system.
	 * @return {@link HttpMcpServer} listening.
	 * @throws Exception If fails to start.
	 */
	static HttpMcpServer startHttp(OfficeBuildTools tools, List<ComponentServer> components, int port)
			throws Exception {
		HttpServletStreamableServerTransportProvider transport = HttpServletStreamableServerTransportProvider.builder()
				.jsonMapper(jsonMapper()).build();
		McpSyncServer server = start(transport, tools, components);
		return new HttpMcpServer(transport, server, port);
	}

	/**
	 * The MCP server listening over HTTP, on the Docker network.
	 */
	static class HttpMcpServer implements AutoCloseable {

		/**
		 * The MCP server.
		 */
		private final McpSyncServer server;

		/**
		 * Embedded servlet container.
		 */
		private final Tomcat tomcat;

		/**
		 * Folder Tomcat keeps its work in.
		 */
		private final Path baseDir;

		private HttpMcpServer(HttpServletStreamableServerTransportProvider transport, McpSyncServer server, int port)
				throws Exception {
			this.server = server;
			this.baseDir = Files.createTempDirectory("officebuild-mcp-");
			Path webRoot = this.baseDir.resolve("webapps/ROOT");
			Files.createDirectories(webRoot);
			this.tomcat = new Tomcat();
			this.tomcat.setBaseDir(this.baseDir.toString());
			this.tomcat.setSilent(true);
			this.tomcat.setPort(port);
			this.tomcat.getConnector();
			Context context = this.tomcat.addContext("", webRoot.toString());
			Tomcat.addServlet(context, "mcp", transport);
			context.addServletMappingDecoded("/mcp", "mcp");
			this.tomcat.start();
		}

		/**
		 * Obtains the port listening.
		 *
		 * @return Port listening.
		 */
		int getPort() {
			return this.tomcat.getConnector().getLocalPort();
		}

		/**
		 * Waits until the server is stopped.
		 */
		void await() {
			this.tomcat.getServer().await();
		}

		@Override
		public void close() {
			try {
				this.tomcat.stop();
			} catch (Exception ex) {
				// Closing
			}
			try {
				this.tomcat.destroy();
			} catch (Exception ex) {
				// Closing
			}
			try {
				this.server.closeGracefully();
			} catch (Exception ex) {
				// Closing
			}
			try (Stream<Path> paths = Files.walk(this.baseDir)) {
				paths.sorted(Comparator.reverseOrder()).forEach((path) -> {
					try {
						Files.delete(path);
					} catch (IOException ex) {
						// Closing
					}
				});
			} catch (IOException ex) {
				// Closing
			}
		}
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
					.title(tool.title()).description(component.getPurpose() + ": "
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

	static McpJsonMapper jsonMapper() {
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
				tools.isPrototyping()
						? tool(json, "build", "Build the application",
								"Builds the application, as Maven install, without its tests, so the person tries each"
										+ " change quickly. The tests are run as the change is released.",
								"{\"type\":\"object\",\"properties\":{" + properties + "}}",
								(arguments, asker, progress, exchange) -> tools.build(false,
										strings(arguments.get("properties")), progress))
						: tool(json, "build", "Build the application",
						"Builds the application, as Maven install. Tests run only when asked, as they can take minutes.",
						"{\"type\":\"object\",\"properties\":{\"tests\":{\"type\":\"boolean\",\"description\":\"Whether to run the tests\"},"
								+ properties + "}}",
						(arguments, asker, progress, exchange) -> tools.build(Boolean.TRUE.equals(arguments.get("tests")),
								strings(arguments.get("properties")), progress)),
				tool(json, "run", "Run the application locally",
						"Runs the application locally, as on AWS, until stopped: builds it, ensures AWS Emulator is running,"
								+ " removes what the application deployed to it before, deploys what it uses, loads its seed data, puts back the usage kept of the change, then starts it."
								+ " Stops it first if running. Gives a fixed status: running with its address, or build_failed,"
								+ " emulator_not_started, deploy_failed, seed_not_loaded, usage_not_restored or"
								+ " application_not_started, with a message saying what is wrong, or stopped when stopped"
								+ " before it started. On seed_not_loaded,"
								+ " correct the seed data the message names, then run again.",
						"{\"type\":\"object\",\"properties\":{"
								+ "\"change\":{\"type\":\"string\",\"description\":\"Change being worked on, a folder of changes, whose usage is put back\"},"
								+ "\"prompt\":{\"type\":\"string\",\"description\":\"Prompt whose change is tried, as <change>/<prompt>, keeping what the person does in its usage file\"},"
								+ "\"startedFrom\":{\"type\":\"string\",\"description\":\"Prompt the change started from, as <change>/<prompt>, whose usage is also put back\"},"
								+ properties + "}}",
						(arguments, asker, progress, exchange) -> tools.run(string(arguments.get("change")),
								string(arguments.get("prompt")), string(arguments.get("startedFrom")),
								strings(arguments.get("properties")), progress)),
				tool(json, "stop", "Stop the application", "Stops the application running locally.",
						"{\"type\":\"object\",\"properties\":{}}",
						(arguments, asker, progress, exchange) -> tools.stop()),
				tool(json, "usage", "What the person did",
						"Asks what the person did in the application last run locally, even once stopped, with a CloudWatch Logs Insights query"
								+ " of its log group. Each usage line has usage, being page, action, timing or error, the visit,"
								+ " and the path. An action has its target, a timing its name and ms, and an error its message."
								+ " Lines kept while trying a change name its change and prompt. Start a query of usage with"
								+ " filter ispresent(usage), such as: filter ispresent(usage) | stats count(*) by usage, prompt",
						"{\"type\":\"object\",\"required\":[\"query\"],\"properties\":{"
								+ "\"query\":{\"type\":\"string\",\"description\":\"Logs Insights query\"},"
								+ "\"days\":{\"type\":\"integer\",\"description\":\"How many days back to look. All 30 kept when not given\"}}}",
						(arguments, asker, progress, exchange) -> tools.usage(string(arguments.get("query")),
								(arguments.get("days") instanceof Number) ? ((Number) arguments.get("days")).intValue()
										: null)),
				tool(json, "messages", "Messages the application sent",
						"Reads the messages, such as emails, the application running locally sent people, to check one was sent"
								+ " and says what it should. They are caught on this computer, so nobody received them, and clear"
								+ " when it is run again. Lists them newest first, each with its id, kind, who it is to, subject and"
								+ " when sent. Give an id to read that one whole, with its text and html. The person sees them by"
								+ " pressing Show messages in Office Assistant. Gives a fixed status: read, sends_none when no component"
								+ " of the application sends messages, unknown_message, not_running or failed.",
						"{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\",\"description\":\"Id of the message to read whole. All are listed when not given\"}}}",
						(arguments, asker, progress, exchange) -> tools.messages(string(arguments.get("id")))),
				tool(json, "costs", "The account's running costs",
						"Gives what the application's AWS account costs to run, as last read, never asking AWS, so causing no charge."
								+ " billing_page means the account is from AWS's new sign up, whose costs only the person sees,"
								+ " on AWS's Billing page at the address given: send them there, and never guess a cost."
								+ " read gives the whole account's: spent and forecast this month against the budget, the months"
								+ " before, any credits left, and each free allowance in use, near marking one close to its limit."
								+ " no_budget means the person has set no running budget, which See your costs in the menu does."
								+ " not_read means the costs have not been read, as AWS is not yet connected.",
						"{\"type\":\"object\",\"properties\":{}}",
						(arguments, asker, progress, exchange) -> tools.costs()),
				tool(json, "live_migrations", "The migrations that are live",
						"Gives the migrations applied to the database of the application that is live, never asking AWS."
								+ " Call it before writing or changing any migration. live names each migration applied:"
								+ " never change or remove one, and put each change to the schema in a new migration after them."
								+ " no_database means no database is live, so every migration is still the change's own."
								+ " not_read means what is live could not be read, so change no migration.",
						"{\"type\":\"object\",\"properties\":{}}",
						(arguments, asker, progress, exchange) -> tools.liveMigrations()),
				tool(json, "list_components", "List the components",
						"Lists the components the application can be made from, such as sign in, storing data, files and email."
								+ " Use a component rather than writing your own, as each is tested, runs locally and deploys to AWS."
								+ " Each has its name, summary, when to use it, the AWS services it uses, whether it is from the platform,"
								+ " and whether the application already uses it: used is direct, through another named in through, or no."
								+ " Never add one used directly again.",
						"{\"type\":\"object\",\"properties\":{}}",
						(arguments, asker, progress, exchange) -> tools.listComponents()),
				tool(json, "describe_component", "Describe a component",
						"Gives one component's guide, with worked examples and rules to follow, its configuration, its AWS services,"
								+ " the components it requires, and what it needs, each with whether it is given once added."
								+ " Read it before using the component, including one already used.",
						"{\"type\":\"object\",\"required\":[\"name\"],\"properties\":{"
								+ "\"name\":{\"type\":\"string\",\"description\":\"Name of the component, as listed\"}}}",
						(arguments, asker, progress, exchange) -> tools.describeComponent(string(arguments.get("name")))),
				tool(json, "add_component", "Add a component",
						"Adds a component to the application's pom.xml, without a version, as the platform manages it,"
								+ " and installs it with its own code, the components it requires first, setting what it can."
								+ " Then add it to the code as its guide says. Gives a fixed status: added, with each need and those"
								+ " still missing, or already_added, or not_found, not_gathered, not_added or not_installed with a message."
								+ " Give each setting still missing with provide.",
						"{\"type\":\"object\",\"required\":[\"name\"],\"properties\":{"
								+ "\"name\":{\"type\":\"string\",\"description\":\"Name of the component, as listed\"}}}",
						(arguments, asker, progress, exchange) -> tools.addComponent(string(arguments.get("name")))),
				tool(json, "provide", "Give a component a setting",
						"Gives a need of a component that is a setting, such as a domain, kept in the component's own settings file."
								+ " Never give a secret or a file, as those are the person's to give, never yours."
								+ " Gives a fixed status: saved, not_valid with the pattern it must match, not_setting when it is"
								+ " not a setting of the component, not_added when the application does not use it, or failed.",
						"{\"type\":\"object\",\"required\":[\"component\",\"need\",\"value\"],\"properties\":{"
								+ "\"component\":{\"type\":\"string\",\"description\":\"Component whose need it is, as its needs name it\"},"
								+ "\"need\":{\"type\":\"string\",\"description\":\"Id of the need\"},"
								+ "\"value\":{\"type\":\"string\",\"description\":\"Value of the setting\"}}}",
						(arguments, asker, progress, exchange) -> tools.provide(string(arguments.get("component")),
								string(arguments.get("need")), string(arguments.get("value")))),
				tool(json, "component_values", "Values a component gives",
						"Gives the values a component works out for elsewhere, such as the callback address a provider's console needs,"
								+ " of the application's Region, and its address once live. Use each exactly as given, never guess one."
								+ " Gives a fixed status: values, no_region, not_added or failed.",
						"{\"type\":\"object\",\"required\":[\"name\"],\"properties\":{"
								+ "\"name\":{\"type\":\"string\",\"description\":\"Name of the component, as listed\"}}}",
						(arguments, asker, progress, exchange) -> tools.componentValues(string(arguments.get("name")))),
				tool(json, "remove_component", "Remove a component",
						"Removes a component from the application with its own code, and the components only it brought that"
								+ " nothing left requires, taking out their settings and its dependency in pom.xml."
								+ " Then take out of the code and the front end what each one's guide put there."
								+ " First tell the person in plain words what removing it takes away, and remove it only once"
								+ " they agree. For a way of signing in, once released nobody can sign in that way any more,"
								+ " administrators included, so check with them that an administrator can still sign in"
								+ " another way, or that they will add one."
								+ " Gives a fixed status: removed with those removed, required_by naming those still requiring it,"
								+ " with nothing changed, not_added or failed.",
						"{\"type\":\"object\",\"required\":[\"name\"],\"properties\":{"
								+ "\"name\":{\"type\":\"string\",\"description\":\"Name of the component, as listed\"}}}",
						(arguments, asker, progress, exchange) -> tools.removeComponent(string(arguments.get("name")))),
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
