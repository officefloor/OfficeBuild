package net.officefloor.build.mcp;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <p>
 * What the OfficeBuild MCP server does: build the application, deploy it to
 * AWS, remove it, and add its users, by running the OfficeBuild goals in the
 * application's project.
 * <p>
 * Every answer is in plain words a person can be told, with what an agent
 * needs to act next. Passwords are typed by the person on a
 * {@link PasswordPage} and given to Maven as environment variables, so never
 * pass through the AI model nor appear in any answer.
 *
 * @author Daniel Sagenschneider
 */
public class OfficeBuildTools {

	/**
	 * The OfficeBuild Maven plugin, its version taken from the project.
	 */
	static final String PLUGIN = "net.officefloor.build:officebuild-maven-plugin";

	/**
	 * Fewest characters of a password, as the user pool's policy,
	 * <code>CognitoUserPoolSettings.MINIMUM_PASSWORD_LENGTH</code>. Checked on
	 * the page, so a slip is caught while the person is there.
	 */
	static final int MINIMUM_PASSWORD_LENGTH = 12;

	/**
	 * Detail giving the page where the person types a password, while waiting
	 * for them, which is not a failure.
	 */
	static final String PASSWORD_PAGE = "passwordPage";

	/**
	 * Longest to wait for the person to type a password, once shown the page.
	 */
	static final Duration PERSON_TIMEOUT = Duration.ofMinutes(10);

	/**
	 * Most lines of Maven's errors given back.
	 */
	private static final int MOST_ERROR_LINES = 30;

	/**
	 * Maven's routine lines, left out of the progress shown.
	 */
	private static final List<String> ROUTINE = List.of("---", "Download", "Installing ", "Copying ", "  from ",
			"Nothing to compile", "Reactor", "Total time", "Finished at", "Scanning for projects", "Building ",
			"Tests are skipped", "BUILD ", "Compiling ", "Recompiling ", "Changes detected");

	/**
	 * Maven's summary of each module, and its build order.
	 */
	private static final Pattern SUMMARY = Pattern.compile(".*(\\.{3,} (SUCCESS|FAILURE|SKIPPED).*|\\[(pom|jar)\\]\\s*)");

	private static final Pattern ADDRESS = Pattern.compile("Application is at (\\S+)");

	/**
	 * Outcome of a tool, in plain words.
	 */
	public static class Outcome {

		private final boolean isSuccess;

		private final String message;

		private final Map<String, Object> details;

		private Outcome(boolean isSuccess, String message, Map<String, Object> details) {
			this.isSuccess = isSuccess;
			this.message = message;
			this.details = details;
		}

		/**
		 * Indicates whether it worked.
		 *
		 * @return <code>true</code> if it worked.
		 */
		public boolean isSuccess() {
			return this.isSuccess;
		}

		/**
		 * Obtains what happened, in plain words.
		 *
		 * @return Message.
		 */
		public String getMessage() {
			return this.message;
		}

		/**
		 * Obtains details for the agent, such as the application's address.
		 *
		 * @return Details.
		 */
		public Map<String, Object> getDetails() {
			return this.details;
		}
	}

	/**
	 * Asks the person to type a password on a {@link PasswordPage}.
	 */
	public interface PersonAsker {

		/**
		 * Asks the person to open the page, if the agent's client can show it to
		 * them itself.
		 *
		 * @param request {@link PasswordPage.Request}.
		 * @return <code>true</code> if the client showed the person the page, so
		 *         the password is waited for, <code>false</code> if the agent must
		 *         ask the person to open it.
		 * @throws Exception If fails.
		 */
		boolean ask(PasswordPage.Request request) throws Exception;
	}

	private final Path folder;

	private final Maven maven;

	private final PasswordPage passwords;

	private final List<ComponentServer> components;

	private final List<String> problems;

	/**
	 * Password requests by what they are for, kept until used.
	 */
	private final Map<String, PasswordPage.Request> pending = new LinkedHashMap<>();

	/**
	 * Instantiate.
	 *
	 * @param folder    Folder of the application's project.
	 * @param maven     {@link Maven}.
	 * @param passwords {@link PasswordPage}.
	 */
	public OfficeBuildTools(Path folder, Maven maven, PasswordPage passwords) {
		this(folder, maven, passwords, List.of(), List.of());
	}

	/**
	 * Instantiate, coordinating the MCP servers of the application's
	 * components.
	 *
	 * @param folder     Folder of the application's project.
	 * @param maven      {@link Maven}.
	 * @param passwords  {@link PasswordPage}.
	 * @param components {@link ComponentServer} instances, in the order to build
	 *                   them.
	 * @param problems   Components whose servers could not be started.
	 */
	public OfficeBuildTools(Path folder, Maven maven, PasswordPage passwords, List<ComponentServer> components,
			List<String> problems) {
		this.folder = folder;
		this.maven = maven;
		this.passwords = passwords;
		this.components = List.copyOf(components);
		this.problems = List.copyOf(problems);
	}

	/**
	 * Builds the application.
	 *
	 * @param isTests    Whether to run its tests.
	 * @param properties Build properties, such as settings the application
	 *                   reads.
	 * @param progress   Receives what Maven is doing.
	 * @return {@link Outcome}.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome build(boolean isTests, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		Project project = Project.find(this.folder);
		List<String> arguments = new ArrayList<>(List.of("-B", "install"));
		if (!isTests) {
			arguments.add("-DskipTests");
		}
		arguments.addAll(properties(properties));
		Run run = this.run(project, arguments, Map.of(), progress);
		return run.isSuccess()
				? new Outcome(true, "Built " + project.getApplication() + (isTests ? ", with its tests passing" : ""),
						Map.of())
				: run.failure("Building " + project.getApplication() + " failed");
	}

	/**
	 * Checks the application: builds every component and runs every test
	 * locally, in a fixed order, stopping at the first failure. Components with
	 * MCP servers of their own first, as the back end's tests may use what they
	 * build, then the back end, built and tested with Maven.
	 *
	 * @param properties Build properties.
	 * @param exchange   Exchange with the agent's client, or <code>null</code>.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome check(Map<String, String> properties, io.modelcontextprotocol.server.McpSyncServerExchange exchange,
			Consumer<String> progress) throws Exception {
		Project project = Project.find(this.folder);
		List<String> checked = new ArrayList<>();
		Outcome failed = this.components(List.of(ComponentServer.BUILD_TOOL, ComponentServer.TEST_TOOL), exchange,
				progress, checked);
		if (failed != null) {
			return failed;
		}

		// The back end, built and tested
		progress.accept("Building and testing the back end");
		List<String> arguments = new ArrayList<>(List.of("-B", "install"));
		arguments.addAll(properties(properties));
		Run run = this.run(project, arguments, Map.of(), progress);
		if (!run.isSuccess()) {
			return run.failure("Building or testing the back end failed");
		}
		checked.add("the back end");
		return new Outcome(true, "Checked " + project.getApplication() + ": built and tested "
				+ String.join(", ", checked) + ". Everything passed", Map.of("checked", checked));
	}

	/**
	 * Runs steps of the agreement on every component, in order, stopping at the
	 * first failure.
	 *
	 * @return {@link Outcome} of the failure, or <code>null</code> if all worked.
	 */
	private Outcome components(List<String> steps, io.modelcontextprotocol.server.McpSyncServerExchange exchange,
			Consumer<String> progress, List<String> built) {
		if (!this.problems.isEmpty()) {
			return new Outcome(false, String.join("\n", this.problems), Map.of("problems", this.problems));
		}
		List<ComponentServer> components = this.components;
		for (String step : steps) {
			boolean isBuild = ComponentServer.BUILD_TOOL.equals(step);
			for (ComponentServer component : components) {
				if (!component.hasTool(step)) {
					if (isBuild) {
						return new Outcome(false, "The MCP server of " + component.getComponent() + " has no "
								+ ComponentServer.BUILD_TOOL + " tool, so cannot be built", Map.of());
					}
					continue;
				}
				progress.accept((isBuild ? "Building " : "Testing ") + component.getComponent());
				io.modelcontextprotocol.spec.McpSchema.CallToolResult result = component.call(step, Map.of(), exchange,
						progress);
				if (Boolean.TRUE.equals(result.isError())) {
					return new Outcome(false, (isBuild ? "Building " : "Testing ") + component.getComponent()
							+ " failed: " + ComponentServer.text(result), Map.of("component", component.getComponent()));
				}
				if (isBuild) {
					built.add(component.getComponent());
				}
			}
		}
		return null;
	}

	/**
	 * Deploys the application to AWS.
	 *
	 * @param profile       AWS profile to sign in with, or <code>null</code> for
	 *                      AWS's usual credentials.
	 * @param administrator User name of the first administrator to make, or
	 *                      <code>null</code> for none. Made only while the
	 *                      application has no administrator.
	 * @param properties    Build properties, such as settings the application
	 *                      reads.
	 * @param asker         {@link PersonAsker}.
	 * @param progress      Receives what is being done.
	 * @return {@link Outcome}.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome deploy(String profile, String administrator, Map<String, String> properties, PersonAsker asker,
			Consumer<String> progress) throws Exception {
		Project project = Project.find(this.folder);

		// The first administrator's password, typed by the person
		Map<String, String> environment = new LinkedHashMap<>();
		String key = null;
		if ((administrator != null) && !administrator.isBlank()) {
			key = "administrator:" + administrator;
			Optional<String> password = this.password(key, "the first administrator, " + administrator, asker);
			if (password.isEmpty()) {
				return this.askPerson(key, "deploy");
			}
			environment.put("OFFICECLOUD_ADMINISTRATOR_USERNAME", administrator);
			environment.put("OFFICECLOUD_ADMINISTRATOR_PASSWORD", password.get());
		}

		// Built first, as what is deployed is what was built
		Outcome failed = this.components(List.of(ComponentServer.BUILD_TOOL), null, progress, new ArrayList<>());
		if (failed != null) {
			this.forget(key);
			return new Outcome(false, failed.getMessage() + ", so nothing was deployed", failed.getDetails());
		}
		List<String> build = new ArrayList<>(List.of("-B", "install", "-DskipTests"));
		build.addAll(properties(properties));
		Run built = this.run(project, build, Map.of(), progress);
		if (!built.isSuccess()) {
			this.forget(key);
			return built.failure("Building " + project.getApplication() + " failed, so nothing was deployed");
		}

		// Deploy
		List<String> arguments = new ArrayList<>(List.of("-B", "-pl", project.getModule(), PLUGIN + ":deploy"));
		arguments.addAll(profile(profile));
		arguments.addAll(properties(properties));
		Run run = this.run(project, arguments, environment, progress);
		this.forget(key);
		if (!run.isSuccess()) {
			return run.failure("Deploying " + project.getApplication() + " failed");
		}
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("application", project.getApplication());
		if (project.getRegion() != null) {
			details.put("region", project.getRegion());
		}
		String address = run.find(ADDRESS);
		if (address != null) {
			details.put("address", address);
		}
		return new Outcome(true, "Deployed " + project.getApplication()
				+ ((address != null) ? ". It is at " + address : ""), details);
	}

	/**
	 * Removes the application from AWS.
	 *
	 * @param profile  AWS profile to sign in with, or <code>null</code>.
	 * @param progress Receives what is being done.
	 * @return {@link Outcome}.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome destroy(String profile, Consumer<String> progress) throws Exception {
		Project project = Project.find(this.folder);
		List<String> arguments = new ArrayList<>(List.of("-B", "-pl", project.getModule(), PLUGIN + ":destroy"));
		arguments.addAll(profile(profile));
		Run run = this.run(project, arguments, Map.of(), progress);
		return run.isSuccess() ? new Outcome(true, "Removed " + project.getApplication() + " from AWS", Map.of())
				: run.failure("Removing " + project.getApplication() + " failed");
	}

	/**
	 * Adds a user to the deployed application, or sets a new password for one.
	 *
	 * @param username        User name.
	 * @param isAdministrator Whether an administrator.
	 * @param profile         AWS profile to sign in with, or <code>null</code>.
	 * @param properties      Build properties.
	 * @param asker           {@link PersonAsker}.
	 * @param progress        Receives what is being done.
	 * @return {@link Outcome}.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome addUser(String username, boolean isAdministrator, String profile, Map<String, String> properties,
			PersonAsker asker, Consumer<String> progress) throws Exception {
		if ((username == null) || username.isBlank()) {
			return new Outcome(false, "A user name is needed", Map.of());
		}
		Project project = Project.find(this.folder);
		String key = "user:" + username;
		Optional<String> password = this.password(key, "user " + username, asker);
		if (password.isEmpty()) {
			return this.askPerson(key, "add_user");
		}
		Map<String, String> environment = new LinkedHashMap<>();
		environment.put("OFFICECLOUD_USER_USERNAME", username);
		environment.put("OFFICECLOUD_USER_PASSWORD", password.get());
		environment.put("OFFICECLOUD_USER_ADMINISTRATOR", isAdministrator ? "yes" : "no");
		List<String> arguments = new ArrayList<>(List.of("-B", "-pl", project.getModule(), PLUGIN + ":user"));
		arguments.addAll(profile(profile));
		arguments.addAll(properties(properties));
		Run run = this.run(project, arguments, environment, progress);
		this.forget(key);
		return run.isSuccess()
				? new Outcome(true, "User " + username + " can now sign in"
						+ (isAdministrator ? ", as an administrator" : ""), Map.of("username", username))
				: run.failure("Adding user " + username + " failed");
	}

	/**
	 * Obtains a password the person types, asking them if not yet typed.
	 */
	private Optional<String> password(String key, String purpose, PersonAsker asker) throws Exception {
		PasswordPage.Request request = this.pending.get(key);
		if ((request == null) || this.passwords.getRequest(request.getId()).isEmpty()) {
			request = this.passwords.request("the password of " + purpose, (password) -> (password
					.length() < MINIMUM_PASSWORD_LENGTH) ? "Use at least " + MINIMUM_PASSWORD_LENGTH + " characters"
							: null);
			this.pending.put(key, request);
		}
		if (request.getPassword().isEmpty() && (asker != null) && asker.ask(request)) {
			return request.await(PERSON_TIMEOUT);
		}
		return request.getPassword();
	}

	/**
	 * Tells the agent to have the person type the password on the page.
	 */
	private Outcome askPerson(String key, String tool) {
		PasswordPage.Request request = this.pending.get(key);
		return new Outcome(false,
				"The person needs to type the password on this page, on this computer: " + request.getAddress()
						+ ". Ask them to open it, then call " + tool + " again with the same details."
						+ " Never ask them to say or type the password to you.",
				Map.of(PASSWORD_PAGE, request.getAddress().toString()));
	}

	private void forget(String key) {
		if (key != null) {
			PasswordPage.Request request = this.pending.remove(key);
			if (request != null) {
				this.passwords.forget(request.getId());
			}
		}
	}

	private static List<String> profile(String profile) {
		return ((profile == null) || profile.isBlank()) ? List.of() : List.of("-Dofficebuild.profile=" + profile);
	}

	private static List<String> properties(Map<String, String> properties) {
		List<String> arguments = new ArrayList<>();
		if (properties != null) {
			properties.forEach((name, value) -> arguments.add("-D" + name + "=" + value));
		}
		return arguments;
	}

	/**
	 * A run of Maven, with what it wrote.
	 */
	private static class Run {

		private final int exit;

		private final List<String> lines;

		private Run(int exit, List<String> lines) {
			this.exit = exit;
			this.lines = lines;
		}

		private boolean isSuccess() {
			return this.exit == 0;
		}

		private String find(Pattern pattern) {
			for (String line : this.lines) {
				Matcher matcher = pattern.matcher(line);
				if (matcher.find()) {
					return matcher.group(1);
				}
			}
			return null;
		}

		private Outcome failure(String what) {
			List<String> errors = this.lines.stream().filter((line) -> line.startsWith("[ERROR]"))
					.map((line) -> line.substring("[ERROR]".length()).trim()).filter((line) -> !line.isEmpty()
							&& !line.startsWith("->") && !line.startsWith("To see the full stack trace")
							&& !line.startsWith("Re-run Maven") && !line.startsWith("For more information")
							&& !line.startsWith("[Help"))
					.limit(MOST_ERROR_LINES).toList();
			return new Outcome(false, what + (errors.isEmpty() ? "" : ": " + String.join("\n", errors)),
					Map.of("errors", errors));
		}
	}

	private Run run(Project project, List<String> arguments, Map<String, String> environment,
			Consumer<String> progress) throws Exception {
		List<String> lines = new ArrayList<>();
		int exit = this.maven.run(project.getFolder(), arguments, environment, (line) -> {
			lines.add(line);
			if (line.startsWith("[INFO] ")) {
				String message = line.substring("[INFO] ".length());
				if (!message.isBlank() && ROUTINE.stream().noneMatch(message::startsWith)
						&& !SUMMARY.matcher(message).matches()) {
					progress.accept(message);
				}
			}
		});
		return new Run(exit, lines);
	}

}
