package net.officefloor.build.mcp;

import java.nio.file.Files;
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
	 * Where Maven puts the database's migrations it builds, in the module that
	 * deploys. Maven copies each migration there but never removes one taken
	 * away, so it is emptied before each build, else a migration removed would
	 * still be run, checked and deployed.
	 */
	static final String BUILT_MIGRATIONS = "target/classes/db/migration";

	/**
	 * Maven's phases that build the migrations.
	 */
	private static final List<String> BUILDING = List.of("process-resources", "compile", "test", "package", "verify",
			"install");

	/**
	 * Maven's summary of each module, and its build order.
	 */
	private static final Pattern SUMMARY = Pattern.compile(".*(\\.{3,} (SUCCESS|FAILURE|SKIPPED).*|\\[(pom|jar)\\]\\s*)");

	private static final Pattern ADDRESS = Pattern.compile("Application is at (\\S+)");

	/**
	 * Start of each status line of <code>officebuild:run</code>, as
	 * <code>RunMojo.STATUS_LINE</code>.
	 */
	static final String RUN_STATUS = "OFFICEBUILD_RUN ";

	/**
	 * Start of the answer's line of <code>officebuild:usage</code>, as
	 * <code>UsageMojo.ANSWER_LINE</code>.
	 */
	static final String USAGE_ANSWER = "OFFICEBUILD_USAGE ";

	/**
	 * Start of the answer's line of <code>officebuild:push</code>, as
	 * <code>PushMojo.ANSWER_LINE</code>.
	 */
	static final String PUSH_ANSWER = "OFFICEBUILD_PUSH ";

	/**
	 * Start of the answer's line of <code>officebuild:destroy</code>, as
	 * <code>DestroyMojo.ANSWER_LINE</code>.
	 */
	static final String DESTROY_ANSWER = "OFFICEBUILD_DESTROY ";

	/**
	 * Start of the line answering the operations stack and its pipeline's run.
	 */
	static final String OPERATIONS_ANSWER = "OFFICEBUILD_OPERATIONS ";

	/**
	 * Start of the line answering a fetch.
	 */
	static final String FETCH_ANSWER = "OFFICEBUILD_FETCH ";

	/**
	 * Start of the line answering what is deployed.
	 */
	static final String DEPLOYED_ANSWER = "OFFICEBUILD_DEPLOYED ";

	/**
	 * Start of the line answering the read only role.
	 */
	static final String INVESTIGATE_ANSWER = "OFFICEBUILD_INVESTIGATE ";

	/**
	 * Start of the line <code>officebuild:costs</code> answers.
	 */
	static final String COSTS_ANSWER = "OFFICEBUILD_COSTS ";

	/**
	 * Start of the answer's line of <code>officebuild:catalogue</code> and
	 * <code>officebuild:add</code>, as
	 * <code>AbstractCatalogueMojo.ANSWER_LINE</code>.
	 */
	static final String CATALOGUE_ANSWER = "OFFICEBUILD_CATALOGUE ";

	/**
	 * Start of the answer's line of the goals running a component's plug in,
	 * such as <code>officebuild:install</code>, as
	 * <code>AbstractComponentMojo.ANSWER_LINE</code>.
	 */
	static final String COMPONENT_ANSWER = "OFFICEBUILD_COMPONENT ";

	/**
	 * Start of the line answering how much of the change the tests ran, as
	 * <code>CoverageMojo.ANSWER_LINE</code>.
	 */
	static final String COVERAGE_ANSWER = "OFFICEBUILD_COVERAGE ";

	/**
	 * Start of the line answering what the security tools found.
	 */
	static final String SECURITY_ANSWER = "OFFICEBUILD_SECURITY ";

	/**
	 * Most of the security tools' findings given in the message.
	 */
	static final int MOST_FINDINGS = 10;

	/**
	 * Environment variable naming the folder what the tests run is measured
	 * into, as <code>Coverage.FOLDER</code>.
	 */
	static final String COVERAGE_FOLDER = "OFFICEBUILD_COVERAGE";

	/**
	 * Folder what the tests run is measured into, within the project, as
	 * <code>CoverageMojo.MEASURES</code>.
	 */
	static final String COVERAGE_MEASURES = "target/officebuild/coverage";

	/**
	 * Detail giving a tool's fixed status, such as of running or checking the
	 * application.
	 */
	static final String STATUS = "status";

	/**
	 * Status of a check where everything built and every test passed.
	 */
	static final String CHECKED = "checked";

	/**
	 * Status of a check where something did not build, or a test failed.
	 */
	static final String CHECK_FAILED = "check_failed";

	/**
	 * Status of checking against earlier code when the folder to check it in
	 * could not be made, so nothing was checked.
	 */
	static final String NOT_CHECKED = "not_checked";

	/**
	 * Status of a check whose tests passed, but whose code did not pass the
	 * quality rules.
	 */
	static final String QUALITY_FAILED = "quality_failed";

	/**
	 * Folder of the black box tests, as the template has them, with their own
	 * data.
	 */
	static final String TESTS = "tests";

	/**
	 * Form of a revision Git is given, so it is never taken as an option.
	 */
	private static final Pattern REVISION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_./~^-]{0,199}");

	/**
	 * Starts the MCP servers of the components of a project in a folder.
	 */
	@FunctionalInterface
	public interface ComponentStarter {

		/**
		 * Starts the MCP servers of the components.
		 *
		 * @param folder   Folder of the project.
		 * @param problems Receives the components whose servers could not be
		 *                 started.
		 * @return {@link ComponentServer} instances, in the order to build them.
		 */
		List<ComponentServer> start(Path folder, List<String> problems);
	}

	/**
	 * Longest to wait for the application to start, once built.
	 */
	static final Duration RUN_TIMEOUT = Duration.ofMinutes(5);

	private static final tools.jackson.databind.ObjectMapper mapper = new tools.jackson.databind.ObjectMapper();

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

	/**
	 * File each request the application answers is added to, or
	 * <code>null</code> for none.
	 */
	private volatile Path requests = null;

	/**
	 * Writes how far the tests have got, or <code>null</code>.
	 */
	private TestProgress testProgress = null;

	/**
	 * Kind of run of the tests written.
	 */
	private String testsKind = TestProgress.CHANGE;

	/**
	 * Whether serving prototyping, where tests are never run.
	 */
	private volatile boolean prototyping = false;

	/**
	 * Whether the tools reaching AWS are left out.
	 */
	private volatile boolean withoutAws = false;

	/**
	 * File keeping the costs <code>officebuild:costs</code> read, or
	 * <code>null</code> if none is kept.
	 */
	private volatile Path costsFile = null;

	/**
	 * File keeping the migrations applied to the database that is live, as
	 * read from AWS as the release started, or <code>null</code> while
	 * prototyping, when they are read from <code>live.json</code> on
	 * <code>main</code>.
	 */
	private volatile Path historyFile = null;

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
	 * The application running locally, or <code>null</code>.
	 */
	private final java.util.concurrent.atomic.AtomicReference<Maven.Started> running = new java.util.concurrent.atomic.AtomicReference<>();

	/**
	 * Sends requests to the application running, for attacking it.
	 */
	private final Requester requester = new Requester();

	/**
	 * Number of the latest run. Stopping moves it on, so a run still starting
	 * sees it was stopped.
	 */
	private final java.util.concurrent.atomic.AtomicLong runs = new java.util.concurrent.atomic.AtomicLong();

	/**
	 * {@link ComponentStarter} for a project in another folder.
	 */
	private final ComponentStarter starter;

	/**
	 * Held while building, so two builds of the application never overlap, such
	 * as a run's and the AI's.
	 */
	private final java.util.concurrent.locks.ReentrantLock building = new java.util.concurrent.locks.ReentrantLock();

	/**
	 * Held while a run starts the application, and while stopping takes it, so
	 * a stop either finds the application started, or the run sees the stop and
	 * starts nothing.
	 */
	private final Object starting = new Object();

	/**
	 * Which of {@link #runs} is building or starting the application, or 0 when
	 * none is, so a build stops it rather than taking away what it starts from.
	 */
	private final java.util.concurrent.atomic.AtomicLong beingRun = new java.util.concurrent.atomic.AtomicLong();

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
		this(folder, maven, passwords, components, problems, (other, otherProblems) -> List.of());
	}

	/**
	 * Instantiate, coordinating the MCP servers of the application's
	 * components, and able to start them for a project in another folder.
	 *
	 * @param folder     Folder of the application's project.
	 * @param maven      {@link Maven}.
	 * @param passwords  {@link PasswordPage}.
	 * @param components {@link ComponentServer} instances, in the order to build
	 *                   them.
	 * @param problems   Components whose servers could not be started.
	 * @param starter    {@link ComponentStarter} for a project in another folder,
	 *                   as when checking against earlier code.
	 */
	public OfficeBuildTools(Path folder, Maven maven, PasswordPage passwords, List<ComponentServer> components,
			List<String> problems, ComponentStarter starter) {
		this.starter = starter;
		this.folder = folder;
		this.maven = maven;
		this.passwords = passwords;
		this.components = List.copyOf(components);
		this.problems = List.copyOf(problems);
	}

	/**
	 * Records each request the application answers while run, adding a line to
	 * the file for each, as <code>officebuild:run</code> does with
	 * <code>-Dofficebuild.requests</code>.
	 *
	 * @param requests File the requests are added to, or <code>null</code> for
	 *                 none.
	 * @return <code>this</code>.
	 */
	public OfficeBuildTools recordRequests(Path requests) {
		this.requests = requests;
		return this;
	}

	/**
	 * Has the tools serve prototyping, where each change is tried by the person
	 * as quickly as can be: {@link #build(boolean, Map, Consumer)} never runs the
	 * tests, and <code>check</code> is not offered. Releasing checks the change.
	 *
	 * @param isPrototyping Whether prototyping.
	 * @return <code>this</code>.
	 */
	public OfficeBuildTools prototyping(boolean isPrototyping) {
		this.prototyping = isPrototyping;
		return this;
	}

	/**
	 * Has the tools write how far the tests have got as they run.
	 *
	 * @param testProgress {@link TestProgress}, or <code>null</code> for none.
	 * @param kind         Kind of run, {@link TestProgress#CHANGE} or
	 *                     {@link TestProgress#BEFORE}.
	 * @return <code>this</code>.
	 */
	public OfficeBuildTools testProgress(TestProgress testProgress, String kind) {
		this.testProgress = testProgress;
		this.testsKind = kind;
		return this;
	}

	/**
	 * Leaves out the tools that reach AWS, <code>deploy</code> and
	 * <code>add_user</code>, as when OfficeAssistant
	 * serves the AI. OfficeAssistant then deploys itself, as the person
	 * presses, with the person's AWS session, which the AI never uses.
	 *
	 * @param isWithoutAws Whether left out.
	 * @return <code>this</code>.
	 */
	public OfficeBuildTools withoutAws(boolean isWithoutAws) {
		this.withoutAws = isWithoutAws;
		return this;
	}

	/**
	 * Indicates whether the tools reaching AWS are left out.
	 *
	 * @return <code>true</code> if left out.
	 */
	public boolean isWithoutAws() {
		return this.withoutAws;
	}

	/**
	 * Reads the costs from the file <code>officebuild:costs</code> keeps them
	 * in, so <code>costs</code> never asks AWS, and can cause no charge.
	 *
	 * @param costsFile File keeping the costs, or <code>null</code> if none is
	 *                  kept.
	 * @return <code>this</code>.
	 */
	public OfficeBuildTools costsFile(Path costsFile) {
		this.costsFile = costsFile;
		return this;
	}

	/**
	 * Reads the migrations that are live from the file OfficeAssistant keeps
	 * them in as it reads them from AWS while releasing, in place of
	 * <code>live.json</code> on <code>main</code>.
	 *
	 * @param historyFile File keeping the migrations read from AWS, or
	 *                    <code>null</code> while prototyping.
	 * @return <code>this</code>.
	 */
	public OfficeBuildTools historyFile(Path historyFile) {
		this.historyFile = historyFile;
		return this;
	}

	/**
	 * Indicates whether the tools serve prototyping.
	 *
	 * @return <code>true</code> when prototyping.
	 */
	public boolean isPrototyping() {
		return this.prototyping;
	}

	/**
	 * Builds the application.
	 *
	 * @param isTests    Whether to run its tests, which never run while prototyping.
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
		boolean isTestsRun = isTests && !this.prototyping;
		if (!isTestsRun) {
			arguments.add("-DskipTests");
		}
		arguments.addAll(properties(properties));
		Run run;
		this.lockToBuild(progress);
		try {
			run = isTestsRun ? this.runTests(project, arguments, Map.of(), progress)
					: this.run(project, arguments, Map.of(), progress);
		} finally {
			this.building.unlock();
		}
		return run.isSuccess()
				? new Outcome(true, "Built " + project.getApplication() + (isTestsRun ? ", with its tests passing" : ""),
						Map.of())
				: run.failure("Building " + project.getApplication() + " failed");
	}

	/**
	 * <p>
	 * Runs the application locally, as on AWS, stopping it first if running:
	 * builds it, then ensures AWS Emulator is running, removes what the
	 * application deployed to it before, deploys what the function uses, loads
	 * the seed data, puts back the usage kept of the change, and starts it. It
	 * keeps running until stopped. Stopping it leaves the emulator running, so
	 * the next run starts quickly.
	 * <p>
	 * Gives a fixed status: <code>running</code> with its address, or a failure
	 * such as <code>build_failed</code> or <code>seed_not_loaded</code>, with a
	 * message saying what is wrong.
	 *
	 * @param change      Change being worked on, whose usage is put back. May be
	 *                    <code>null</code>.
	 * @param prompt      Prompt whose change is tried, as
	 *                    <code>&lt;change&gt;/&lt;prompt&gt;</code>, keeping what
	 *                    the person does. May be <code>null</code> to keep none.
	 * @param startedFrom Prompt the change started from, whose usage is also put
	 *                    back. May be <code>null</code>.
	 * @param properties  Build properties.
	 * @param progress    Receives what is being done.
	 * @return {@link Outcome}.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome run(String change, String prompt, String startedFrom, Map<String, String> properties,
			Consumer<String> progress) throws Exception {
		long number;
		this.stop();
		synchronized (this.starting) {
			number = this.runs.get();
			this.beingRun.set(number);
		}
		try {
			return this.run(number, change, prompt, startedFrom, properties, progress);
		} finally {
			this.beingRun.compareAndSet(number, 0);
		}
	}

	/**
	 * Builds then runs the application, unless stopped meanwhile.
	 */
	private Outcome run(long number, String change, String prompt, String startedFrom,
			Map<String, String> properties, Consumer<String> progress) throws Exception {
		Project project = Project.find(this.folder);

		// Built first, as what runs is what was built
		this.building.lock();
		try {
			if (this.runs.get() != number) {
				return stopped(); // building now would rewrite what a later run starts from
			}
			Outcome failed = this.components(List.of(ComponentServer.BUILD_TOOL), null, progress, new ArrayList<>());
			if (failed != null) {
				return status(failed, "build_failed");
			}
			List<String> build = new ArrayList<>(List.of("-B", "install", "-DskipTests"));
			build.addAll(properties(properties));
			Run built = this.run(project, build, Map.of(), progress);
			if (!built.isSuccess()) {
				return status(built.failure("Building " + project.getApplication() + " failed"), "build_failed");
			}
		} finally {
			this.building.unlock();
		}

		// Run, until its status
		List<String> arguments = new ArrayList<>(List.of("-B", "-pl", project.getModule(), PLUGIN + ":run"));
		if (change != null) {
			arguments.add("-Dofficebuild.change=" + change);
		}
		if (prompt != null) {
			arguments.add("-Dofficebuild.prompt=" + prompt);
		}
		if (startedFrom != null) {
			arguments.add("-Dofficebuild.startedFrom=" + startedFrom);
		}
		if (this.requests != null) {
			arguments.add("-Dofficebuild.requests=" + this.requests.toAbsolutePath());
		}
		arguments.addAll(properties(properties));
		java.util.concurrent.CompletableFuture<Map<String, Object>> status = new java.util.concurrent.CompletableFuture<>();
		List<String> errors = java.util.Collections.synchronizedList(new ArrayList<>());
		Maven.Started started;
		synchronized (this.starting) {
			if (this.runs.get() != number) {
				return stopped();
			}
			started = this.maven.start(project.getFolder(), arguments, Map.of(), (line) -> {
				int index = line.indexOf(RUN_STATUS);
				if (index >= 0) {
					try {
						@SuppressWarnings("unchecked")
						Map<String, Object> read = mapper.readValue(line.substring(index + RUN_STATUS.length()),
								Map.class);
						status.complete(read);
					} catch (Exception ex) {
						// Not a status
					}
				} else if (line.startsWith("[ERROR]") && (errors.size() < MOST_ERROR_LINES)) {
					errors.add(line.substring("[ERROR]".length()).trim());
				} else if (line.startsWith("[INFO] ") && !status.isDone()) {
					String message = line.substring("[INFO] ".length());
					if (!message.isBlank() && ROUTINE.stream().noneMatch(message::startsWith)
							&& !SUMMARY.matcher(message).matches() && !message.startsWith("[")) {
						progress.accept(message);
					}
				}
			});
			this.running.set(started);
		}
		Map<String, Object> result = null;
		long end = System.currentTimeMillis() + RUN_TIMEOUT.toMillis();
		while ((result == null) && (System.currentTimeMillis() < end)) {
			if (this.runs.get() != number) {
				this.running.compareAndSet(started, null);
				started.stop();
				return stopped();
			}
			try {
				result = status.get(500, java.util.concurrent.TimeUnit.MILLISECONDS);
			} catch (java.util.concurrent.TimeoutException ex) {
				if (!started.isAlive()) {
					Thread.sleep(500); // its last lines
					result = status.getNow(Map.of(STATUS, "application_not_started", "message",
							"Running " + project.getApplication() + " failed"
									+ (errors.isEmpty() ? "" : ": " + String.join("\n", errors))));
				}
			}
		}
		if (result == null) {
			result = Map.of(STATUS, "application_not_started", "message", project.getApplication()
					+ " did not start within " + RUN_TIMEOUT.toMinutes() + " minutes");
		}
		Map<String, Object> details = new LinkedHashMap<>(result);
		if (!"running".equals(details.get(STATUS))) {
			this.running.compareAndSet(started, null);
			started.stop();
			if (this.runs.get() != number) {
				return stopped(); // ended by being stopped, not by failing
			}
			return new Outcome(false, String.valueOf(details.get("message")), details);
		}
		Object certificate = details.get("certificate");
		try {
			this.requester.started(String.valueOf(details.get("address")),
					(certificate == null) ? null : Path.of(String.valueOf(certificate)));
		} catch (Exception ex) {
			this.requester.stopped(); // running, though not to be attacked
		}
		return new Outcome(true, project.getApplication() + " is running at " + details.get("address"), details);
	}

	/**
	 * Sends a request to the application running, and nowhere else, as
	 * {@link Requester#SIGNED_OUT} or a seed user, whom it signs in, for attacking
	 * it before a release. The application records each request it answers.
	 *
	 * @param method  Method.
	 * @param path    Path, with any query.
	 * @param headers Headers. May be <code>null</code>.
	 * @param body    Body. May be <code>null</code>.
	 * @param as      Who sends it: {@link Requester#SIGNED_OUT} or a seed user's
	 *                name.
	 * @return {@link Outcome}, with the fixed <code>status</code>:
	 *         <code>answered</code> with the answer's <code>code</code>,
	 *         <code>headers</code> and <code>body</code>, or
	 *         <code>not_running</code>, <code>not_allowed</code>,
	 *         <code>unknown_user</code>, <code>no_sign_in</code>,
	 *         <code>not_signed_in</code> or <code>failed</code>.
	 */
	public Outcome request(String method, String path, Map<String, String> headers, String body, String as) {
		if (!this.isRunning()) {
			this.requester.stopped();
		}
		Requester.Answer answer = this.requester.request(this.folder, method, path, headers, body, as);
		return new Outcome(answer.isAnswered(), answer.message(), answer.details());
	}

	/**
	 * Reads the messages the application running locally sent people, caught
	 * on this computer.
	 *
	 * @param id Id of the message to read whole, or <code>null</code> to list
	 *           them.
	 * @return {@link Outcome}.
	 */
	public Outcome messages(String id) {
		if (!this.isRunning()) {
			this.requester.stopped();
		}
		Requester.Answer answer = this.requester.readMessages(id);
		return new Outcome(answer.isAnswered(), answer.message(), answer.details());
	}

	/**
	 * Stops the application running locally.
	 *
	 * @return {@link Outcome}.
	 * @throws InterruptedException If interrupted waiting.
	 */
	public Outcome stop() throws InterruptedException {
		Maven.Started stopping;
		synchronized (this.starting) {
			this.runs.incrementAndGet(); // a run still starting stops once built
			stopping = this.running.getAndSet(null);
		}
		this.requester.stopped();
		if (stopping == null) {
			return new Outcome(true, "The application was not running", Map.of(STATUS, "stopped"));
		}
		stopping.stop();
		return new Outcome(true, "Stopped the application", Map.of(STATUS, "stopped"));
	}

	/**
	 * Indicates whether the application is running locally.
	 *
	 * @return <code>true</code> if running.
	 */
	public boolean isRunning() {
		Maven.Started current = this.running.get();
		return (current != null) && current.isAlive();
	}

	/**
	 * <p>
	 * Stops the application running locally, or being started, as building
	 * rewrites what it runs from: the back end's classes and the front end's
	 * built files.
	 * <p>
	 * Until something is built, the application keeps running as the person left
	 * it, so the AI sees and works its window. OfficeAssistant sees it stop and
	 * shows the person it is being built.
	 *
	 * @param progress Receives what is being done.
	 * @throws InterruptedException If interrupted waiting.
	 */
	void stopToBuild(Consumer<String> progress) throws InterruptedException {
		if ((this.running.get() != null) || this.isBeingRun()) {
			progress.accept("Stopping the application, to build it");
			this.stop();
		}
	}

	/**
	 * Indicates whether the application is being built or started, to run.
	 *
	 * @return <code>true</code> if being run, and not stopped since.
	 */
	boolean isBeingRun() {
		long run = this.beingRun.get();
		return (run != 0) && (run == this.runs.get());
	}

	/**
	 * Holds {@link #building}, with the application stopped. Stopped before
	 * waiting, so it is not started for nothing, and again once held, as it may
	 * have been run while waiting.
	 *
	 * @param progress Receives what is being done.
	 * @throws InterruptedException If interrupted waiting.
	 */
	private void lockToBuild(Consumer<String> progress) throws InterruptedException {
		this.stopToBuild(progress);
		this.building.lock();
		try {
			this.stopToBuild(progress);
		} catch (InterruptedException | RuntimeException ex) {
			this.building.unlock();
			throw ex;
		}
	}

	/**
	 * Outcome of a run stopped before it started.
	 */
	private static Outcome stopped() {
		return new Outcome(false, "Stopped before it started", Map.of(STATUS, "stopped"));
	}

	/**
	 * Asks what the person did in the application last run locally, with a Logs
	 * Insights query of its log group. Each usage line has <code>usage</code>,
	 * <code>visit</code> and <code>path</code>, and those kept while trying a
	 * change name its <code>change</code> and <code>prompt</code>.
	 *
	 * @param query Logs Insights query, such as
	 *              <code>filter ispresent(usage) | stats count(*) by usage, prompt</code>.
	 * @param days  How many days back to look, or <code>null</code> for the 30
	 *              kept.
	 * @return {@link Outcome}, with the <code>rows</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome usage(String query, Integer days) throws Exception {
		if ((query == null) || query.isBlank()) {
			return new Outcome(false, "Give a Logs Insights query", Map.of(STATUS, "query_failed"));
		}
		Project project = Project.find(this.folder);
		List<String> arguments = new ArrayList<>(
				List.of("-B", "-pl", project.getModule(), PLUGIN + ":usage", "-Dofficebuild.query=" + query));
		if (days != null) {
			arguments.add("-Dofficebuild.days=" + days);
		}
		Map<String, Object> answer = null;
		Run run = this.run(project, arguments, Map.of(), (message) -> {
		});
		for (String line : run.lines) {
			int index = line.indexOf(USAGE_ANSWER);
			if (index >= 0) {
				@SuppressWarnings("unchecked")
				Map<String, Object> read = mapper.readValue(line.substring(index + USAGE_ANSWER.length()), Map.class);
				answer = read;
			}
		}
		if (answer == null) {
			return status(run.failure("The query failed"), "query_failed");
		}
		Map<String, Object> details = new LinkedHashMap<>(answer);
		if (!"answered".equals(details.get(STATUS))) {
			return new Outcome(false, String.valueOf(details.get("message")), details);
		}
		return new Outcome(true, mapper.writeValueAsString(details.get("rows")), details);
	}

	/**
	 * Gives the account's costs, as <code>officebuild:costs</code> last kept
	 * them. AWS is never asked, so no charge is caused. Answers
	 * <code>billing_page</code>, with the <code>address</code> of AWS's Billing
	 * page, for an account from AWS's new sign up, whose costs only the person
	 * sees there, <code>read</code> with the figures of the account's Budget,
	 * <code>no_budget</code> when it has none, or <code>not_read</code>.
	 *
	 * @return {@link Outcome}.
	 */
	public Outcome costs() {
		Path file = this.costsFile;
		Map<String, Object> costs = null;
		if ((file != null) && Files.isRegularFile(file)) {
			try {
				@SuppressWarnings("unchecked")
				Map<String, Object> read = mapper.readValue(Files.readString(file), Map.class);
				costs = read;
			} catch (Exception ex) {
				costs = null; // as if not read
			}
		}
		Object status = (costs == null) ? null : costs.get(STATUS);
		if ("read".equals(status) || "no_budget".equals(status)) {
			Map<String, Object> given = new LinkedHashMap<>(costs);
			given.remove("account"); // the person's, so never given to the AI
			return new Outcome(true, "read".equals(status)
					? "The whole account's costs, in US dollars, as AWS gave them when read. spent and forecast are of"
							+ " the month from month, in UTC, and budget is what the person wants to stay within. Either"
							+ " missing means AWS has not worked it out yet. near marks a free allowance close to its"
							+ " limit. Give only these figures, and never guess a cost"
					: "The account has no running budget, so what it spends is not known. The person sets one with See"
							+ " your costs, in the menu. near marks a free allowance close to its limit. Never guess a"
							+ " cost",
					given);
		}
		if (!"billing_page".equals(status)) {
			return new Outcome(false, "The costs have not been read. They are read once connected to AWS",
					Map.of(STATUS, "not_read"));
		}
		return new Outcome(true, "The costs are on AWS's Billing page, " + costs.get("address")
				+ ", where only the person sees them. Send them there to look, and never guess a cost", costs);
	}

	/**
	 * File on <code>main</code> keeping what is live, written by OfficeAssistant
	 * as the application goes live.
	 */
	static final String LIVE_FILE = "live.json";

	/**
	 * <p>
	 * Gives the migrations applied to the application's database that is live,
	 * so the AI never changes one, and puts each change to the schema in a new
	 * migration. AWS is never asked: while releasing they are as OfficeAssistant
	 * read them from AWS as the release started, and while prototyping as
	 * <code>live.json</code> on <code>main</code> keeps them.
	 * <p>
	 * Answers <code>live</code>, with each migration's <code>version</code> and
	 * <code>script</code>, <code>no_database</code> when no database is live, or
	 * <code>not_read</code>, with where it is from in <code>source</code>,
	 * <code>live_database</code> or <code>main</code>.
	 *
	 * @return {@link Outcome}.
	 */
	public Outcome liveMigrations() {
		Path file = this.historyFile;
		String source = (file != null) ? "live_database" : "main";
		tools.jackson.databind.JsonNode live = null;
		String status;
		try {
			if (file != null) {
				live = Files.isRegularFile(file) ? mapper.readTree(Files.readString(file)) : null;
				String read = (live == null) ? null : live.path(STATUS).asString(null);
				status = ("live".equals(read) || "no_database".equals(read)) ? read : "not_read";
			} else {
				Git.Result shown = Git.run(this.folder, "show", "main:" + LIVE_FILE);
				live = shown.isSuccess() ? mapper.readTree(shown.output()) : null;
				status = ((live != null) && live.path("applied").isArray() && !live.path("applied").isEmpty()) ? "live"
						: "no_database";
			}
		} catch (Exception ex) {
			status = "not_read";
		}
		List<Map<String, Object>> applied = new ArrayList<>();
		if ("live".equals(status)) {
			for (tools.jackson.databind.JsonNode each : live.path("applied")) {
				Map<String, Object> migration = new LinkedHashMap<>();
				migration.put("version", each.path("version").asString(null));
				migration.put("script", each.path("script").asString(null));
				applied.add(migration);
			}
			if (applied.isEmpty()) {
				status = "no_database";
			}
		}
		Map<String, Object> details = new LinkedHashMap<>();
		details.put(STATUS, status);
		details.put("source", source);
		details.put("applied", applied);
		switch (status) {
		case "live":
			List<String> scripts = applied.stream().map((migration) -> String.valueOf(migration.get("script"))).toList();
			return new Outcome(true, "The database that is live has these migrations applied: "
					+ String.join(", ", scripts) + ". Never change or remove them, as the live database can not follow."
					+ " Put each change to the schema in a new migration, numbered after the last of them", details);
		case "no_database":
			return new Outcome(true, "No database is live, so every migration is still the change's own", details);
		default:
			return new Outcome(false, "What is live could not be read. Change no migration until it is", details);
		}
	}

	/**
	 * Lists the components the application can be made from, each with its
	 * summary, when to use it, its AWS services, whether it is from the platform,
	 * and whether the application already uses it: <code>direct</code>,
	 * <code>through</code> another, named in <code>through</code>, or
	 * <code>no</code>.
	 *
	 * @return {@link Outcome}, with the <code>components</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome listComponents() throws Exception {
		Map<String, Object> answer = this.catalogue(List.of());
		if (!"listed".equals(answer.get(STATUS))) {
			return new Outcome(false, String.valueOf(answer.get("message")), answer);
		}
		return new Outcome(true, mapper.writeValueAsString(answer.get("components")), answer);
	}

	/**
	 * Describes one component in full: its guide, with worked examples, its
	 * configuration and its AWS services.
	 *
	 * @param name Name of the component, as listed.
	 * @return {@link Outcome}, with the <code>component</code>.
	 * @throws Exception If fails to run Maven.
	 */
	@SuppressWarnings("unchecked")
	public Outcome describeComponent(String name) throws Exception {
		if ((name == null) || name.isBlank()) {
			return new Outcome(false, "Give the component's name, as listed", Map.of(STATUS, "not_found"));
		}
		Map<String, Object> answer = this.catalogue(List.of("-Dofficebuild.name=" + name));
		if (!"described".equals(answer.get(STATUS))) {
			return new Outcome(false, String.valueOf(answer.get("message")), answer);
		}
		Map<String, Object> component = (Map<String, Object>) answer.get("component");
		StringBuilder message = new StringBuilder(String.valueOf(component.get("guide")).trim());
		message.append("\n\n## Configuration\n\n");
		List<Object> configuration = (List<Object>) component.getOrDefault("configuration", List.of());
		if (configuration.isEmpty()) {
			message.append("None.\n");
		}
		for (Object setting : configuration) {
			Map<String, Object> property = (Map<String, Object>) setting;
			message.append("* `").append(property.get("property")).append("`: ").append(property.get("description"))
					.append('\n');
		}
		message.append("\n## AWS services\n\n");
		for (Object service : (List<Object>) component.getOrDefault("services", List.of())) {
			Map<String, Object> used = (Map<String, Object>) service;
			message.append("* ").append(used.get("service")).append(": ").append(used.get("resources")).append('\n');
		}
		String used = String.valueOf(component.get("used"));
		List<Object> requires = (List<Object>) component.getOrDefault("requires", List.of());
		if (!requires.isEmpty()) {
			message.append("\n## What it requires\n\nAdding it adds these first, if not yet added: ")
					.append(String.join(", ", requires.stream().map(String::valueOf).toList())).append(".\n");
		}
		List<Map<String, Object>> needs = (List<Map<String, Object>>) (Object) component.getOrDefault("needs",
				List.of());
		if (!needs.isEmpty() || !requires.isEmpty()) {
			Map<String, Object> state = null;
			if ("direct".equals(used) || "through".equals(used)) {
				state = this.component("needs", name, List.of());
				answer.put("needs", state.get("needs"));
			}
			needs(message, (state != null) && "needs".equals(state.get(STATUS))
					? (List<Map<String, Object>>) state.get("needs")
					: needs);
		}
		message.append('\n').append(switch (used) {
		case "direct" -> "The application already uses it, so never add it again.";
		case "through" -> "The application has it through " + component.get("through")
				+ ", but it is not yet added in the code. Add it to use it.";
		default -> "The application does not use it yet.";
		});
		return new Outcome(true, message.toString(), answer);
	}

	/**
	 * Writes the needs of a component, each with whether it is given when known.
	 */
	private static void needs(StringBuilder message, List<Map<String, Object>> needs) {
		if (needs.isEmpty()) {
			return;
		}
		message.append("\n## What it needs\n\n");
		for (Map<String, Object> need : needs) {
			message.append("* `").append(need.get("id")).append('`');
			if (need.get("component") != null) {
				message.append(" of ").append(need.get("component"));
			}
			message.append(", a ").append(need.get("kind")).append(": ").append(need.get("description"));
			Object state = need.get("state");
			if ("given".equals(state)) {
				message.append(" Given.");
			} else if ("missing".equals(state)) {
				message.append(" Still missing.");
			}
			message.append('\n');
		}
		message.append("\nGive a setting with provide. A secret or a file is the person's to give, never yours.\n");
	}

	/**
	 * Adds a component to the application's <code>pom.xml</code>, then installs
	 * it with its plug in, those it requires first. It is then added to the code
	 * as its guide says.
	 *
	 * @param name Name of the component, as listed.
	 * @return {@link Outcome}: <code>added</code>, with each need,
	 *         <code>already_added</code>, or a failure.
	 * @throws Exception If fails to run Maven.
	 */
	@SuppressWarnings("unchecked")
	public Outcome addComponent(String name) throws Exception {
		if ((name == null) || name.isBlank()) {
			return new Outcome(false, "Give the component's name, as listed", Map.of(STATUS, "not_found"));
		}
		Path pom = this.folder.resolve(Project.find(this.folder).getModule()).resolve("pom.xml");
		String before = Files.isRegularFile(pom) ? Files.readString(pom) : null;
		Map<String, Object> answer = this.catalogue(List.of("-Dofficebuild.name=" + name, PLUGIN + ":add"));
		Object status = answer.get(STATUS);
		if ("already_added".equals(status)) {
			return new Outcome(true, answer.get("name") + " is already in " + answer.get("pom"), answer);
		} else if (!"added".equals(status)) {
			return new Outcome(false, String.valueOf(answer.get("message")), answer);
		}
		String added = "Added " + answer.get("name") + " to " + answer.get("pom");
		if (!Boolean.TRUE.equals(answer.get("plugIn"))) {
			return new Outcome(true, added + ". Now add it to the code as its guide says", answer);
		}

		// Install it, those it requires first, else take it out again
		Map<String, Object> installed = this.component("install", String.valueOf(answer.get("name")), List.of());
		if (!"installed".equals(installed.get(STATUS))) {
			if (before != null) {
				Files.writeString(pom, before);
			}
			Map<String, Object> details = new LinkedHashMap<>(installed);
			details.put(STATUS, "not_installed");
			return new Outcome(false, "It could not be installed, so is not added: " + installed.get("message"),
					details);
		}
		Map<String, Object> details = new LinkedHashMap<>(answer);
		details.put("installed", installed.get("installed"));
		details.put("settings", installed.get("settings"));
		List<Map<String, Object>> needs = (List<Map<String, Object>>) installed.getOrDefault("needs", List.of());
		details.put("needs", needs);
		List<Map<String, Object>> missing = needs.stream().filter((need) -> "missing".equals(need.get("state")))
				.toList();
		details.put("missing", missing.stream().map((need) -> need.get("component") + "." + need.get("id")).toList());
		StringBuilder message = new StringBuilder(added).append(", installing ")
				.append(String.join(", ", ((List<Object>) installed.get("installed")).stream().map(String::valueOf)
						.toList()))
				.append(". Now add it to the code as its guide says.\n");
		needs(message, needs);
		return new Outcome(true, message.toString().trim(), details);
	}

	/**
	 * Gives a need of a component that is a setting, such as the domain of sign
	 * in. A secret or file is the person's to give, never the AI's.
	 *
	 * @param name  Name of the component whose need it is, as its needs name it.
	 * @param need  Id of the need.
	 * @param value Value of the setting.
	 * @return {@link Outcome}: <code>saved</code>, <code>not_valid</code> with
	 *         its <code>pattern</code>, <code>not_setting</code>, or a failure.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome provide(String name, String need, String value) throws Exception {
		if ((name == null) || name.isBlank() || (need == null) || need.isBlank()) {
			return new Outcome(false, "Give the component and the id of its need, as its needs name them",
					Map.of(STATUS, "not_setting"));
		}
		if ((value == null) || value.isBlank()) {
			return new Outcome(false, "Give the setting's value", Map.of(STATUS, "not_valid", "need", need));
		}
		Map<String, Object> answer = this.component("setting", name,
				List.of("-Dofficebuild.need=" + need.trim(), "-Dofficebuild.value=" + value.trim()));
		return switch (String.valueOf(answer.get(STATUS))) {
		case "saved" -> new Outcome(true, "Saved " + need + " of " + name + " in " + answer.get("settings"), answer);
		case "not_valid" -> new Outcome(false, "That is not a valid " + need + ". It must match " + answer.get("pattern"),
				answer);
		case "not_setting" -> new Outcome(false, need + " is not a setting of " + name
				+ ". A secret or a file is the person's to give, never yours", answer);
		default -> new Outcome(false, String.valueOf(answer.get("message")), answer);
		};
	}

	/**
	 * Gives the values a component works out for elsewhere, such as the address
	 * a provider's console needs, of the application's Region, and its address
	 * once deployed.
	 *
	 * @param name Name of the component.
	 * @return {@link Outcome}: <code>values</code>, <code>no_region</code>, or a
	 *         failure.
	 * @throws Exception If fails to run Maven.
	 */
	@SuppressWarnings("unchecked")
	public Outcome componentValues(String name) throws Exception {
		if ((name == null) || name.isBlank()) {
			return new Outcome(false, "Give the component's name, as listed", Map.of(STATUS, "not_added"));
		}
		Project project = Project.find(this.folder);
		List<String> arguments = new ArrayList<>();
		if (project.getRegion() != null) {
			arguments.add("-Dofficebuild.region=" + project.getRegion());
		}
		Path deployed = project.getDeployedFile("production");
		if (Files.isRegularFile(deployed)) {
			String address = mapper.readTree(Files.readString(deployed)).path("address").asString(null);
			if ((address != null) && !address.isBlank()) {
				arguments.add("-Dofficebuild.address=" + address);
			}
		}
		Map<String, Object> answer = this.component("values", name, arguments);
		if (!"values".equals(answer.get(STATUS))) {
			return new Outcome(false, String.valueOf(answer.get("message")), answer);
		}
		List<Map<String, Object>> values = (List<Map<String, Object>>) answer.getOrDefault("values", List.of());
		if (values.isEmpty()) {
			return new Outcome(true, name + " gives no values for elsewhere", answer);
		}
		StringBuilder message = new StringBuilder("Use each exactly as given, never one of your own:\n");
		for (Map<String, Object> value : values) {
			message.append("* `").append(value.get("id")).append("`, ").append(value.get("description")).append(": ")
					.append(value.get("value")).append('\n');
		}
		return new Outcome(true, message.toString().trim(), answer);
	}

	/**
	 * Removes a component from the application with its plug in, and those only
	 * it brought that nothing left requires. What its guide put in the code and
	 * the front end is then taken out.
	 *
	 * @param name Name of the component.
	 * @return {@link Outcome}: <code>removed</code>, <code>required_by</code>, or
	 *         a failure.
	 * @throws Exception If fails to run Maven.
	 */
	@SuppressWarnings("unchecked")
	public Outcome removeComponent(String name) throws Exception {
		if ((name == null) || name.isBlank()) {
			return new Outcome(false, "Give the component's name, as listed", Map.of(STATUS, "not_added"));
		}
		Map<String, Object> answer = this.component("remove", name, List.of());
		switch (String.valueOf(answer.get(STATUS))) {
		case "removed":
			List<Object> removed = (List<Object>) answer.getOrDefault("removed", List.of(name));
			return new Outcome(true, "Removed " + String.join(", ", removed.stream().map(String::valueOf).toList())
					+ ". Now take out of the code and the front end what each one's guide put there,"
					+ " then build to check nothing still uses them", answer);
		case "required_by":
			List<Object> by = (List<Object>) answer.getOrDefault("by", List.of());
			return new Outcome(false, name + " is still required by "
					+ String.join(", ", by.stream().map(String::valueOf).toList()) + ", so nothing is removed", answer);
		default:
			return new Outcome(false, String.valueOf(answer.get("message")), answer);
		}
	}

	/**
	 * Runs a goal running a component's plug in, in the application's own build,
	 * and reads its answer.
	 */
	private Map<String, Object> component(String goal, String name, List<String> arguments) throws Exception {
		Project project = Project.find(this.folder);
		List<String> command = new ArrayList<>(List.of("-B", "-pl", project.getModule(), "-Dofficebuild.name=" + name));
		command.addAll(arguments);
		command.add(PLUGIN + ":" + goal);
		Run run = this.run(project, command, Map.of(), (message) -> {
		});
		Map<String, Object> answer = null;
		for (String line : run.lines) {
			int index = line.indexOf(COMPONENT_ANSWER);
			if (index >= 0) {
				@SuppressWarnings("unchecked")
				Map<String, Object> read = mapper.readValue(line.substring(index + COMPONENT_ANSWER.length()),
						Map.class);
				answer = read;
			}
		}
		if (answer == null) {
			Outcome failure = run.failure("The plug in of " + name + " failed");
			Map<String, Object> details = new LinkedHashMap<>(failure.getDetails());
			details.put(STATUS, "failed");
			details.put("message", failure.getMessage());
			return details;
		}
		return answer;
	}

	/**
	 * Runs a goal of the catalogue, <code>officebuild:catalogue</code> unless the
	 * arguments name another, and reads its answer.
	 */
	private Map<String, Object> catalogue(List<String> arguments) throws Exception {
		Project project = Project.find(this.folder);
		List<String> command = new ArrayList<>(List.of("-B", "-pl", project.getModule()));
		command.addAll(arguments);
		if (command.stream().noneMatch((argument) -> argument.startsWith(PLUGIN + ":"))) {
			command.add(PLUGIN + ":catalogue");
		}
		Run run = this.run(project, command, Map.of(), (message) -> {
		});
		Map<String, Object> answer = null;
		for (String line : run.lines) {
			int index = line.indexOf(CATALOGUE_ANSWER);
			if (index >= 0) {
				@SuppressWarnings("unchecked")
				Map<String, Object> read = mapper.readValue(line.substring(index + CATALOGUE_ANSWER.length()),
						Map.class);
				answer = read;
			}
		}
		if (answer == null) {
			Outcome failure = run.failure("Failed to gather the components");
			Map<String, Object> details = new LinkedHashMap<>(failure.getDetails());
			details.put(STATUS, "not_gathered");
			details.put("message", failure.getMessage());
			return details;
		}
		return answer;
	}

	/**
	 * Gives a failure its fixed status.
	 */
	private static Outcome status(Outcome failure, String status) {
		Map<String, Object> details = new LinkedHashMap<>(failure.getDetails());
		details.put(STATUS, status);
		details.put("message", failure.getMessage());
		return new Outcome(false, failure.getMessage(), details);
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
		return this.check(true, properties, exchange, progress);
	}

	/**
	 * Checks the application, as {@link #check(Map, io.modelcontextprotocol.server.McpSyncServerExchange, Consumer)}
	 * does, choosing whether to check the quality of its code.
	 *
	 * @param isQuality  Whether to check the quality of the code, once the
	 *                   tests pass.
	 * @param properties Build properties.
	 * @param exchange   Exchange with the agent's client, or <code>null</code>.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the status <code>checked</code>,
	 *         <code>check_failed</code>, or <code>quality_failed</code> when the
	 *         tests passed but the code's quality did not.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome check(boolean isQuality, Map<String, String> properties,
			io.modelcontextprotocol.server.McpSyncServerExchange exchange, Consumer<String> progress)
			throws Exception {
		return this.check(isQuality, null, properties, exchange, progress);
	}

	/**
	 * Checks the application, as {@link #check(boolean, Map, io.modelcontextprotocol.server.McpSyncServerExchange, Consumer)}
	 * does, and measures how many of the lines changed since a commit the tests
	 * ran.
	 *
	 * @param isQuality  Whether to check the quality of the code, once the
	 *                   tests pass.
	 * @param since      Commit the lines changed since are measured, or
	 *                   <code>null</code> to not measure.
	 * @param properties Build properties.
	 * @param exchange   Exchange with the agent's client, or <code>null</code>.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, as for checking, with <code>coverage</code> once
	 *         everything passed: <code>measured</code> with <code>backEnd</code>
	 *         and <code>frontEnd</code>, each with its <code>lines</code> and
	 *         those <code>covered</code>, or <code>not_measured</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome check(boolean isQuality, String since, Map<String, String> properties,
			io.modelcontextprotocol.server.McpSyncServerExchange exchange, Consumer<String> progress)
			throws Exception {
		if ((since != null) && !REVISION.matcher(since).matches()) {
			return new Outcome(false, "Give the commit the lines changed since are measured",
					Map.of(STATUS, CHECK_FAILED));
		}
		return this.check(properties, exchange, progress, "install", isQuality, since);
	}

	/**
	 * Checks the application, with the goal that builds and tests the back end,
	 * and whether to check the quality of its code. Nothing else is built until
	 * it ends.
	 */
	private Outcome check(Map<String, String> properties, io.modelcontextprotocol.server.McpSyncServerExchange exchange,
			Consumer<String> progress, String goal, boolean isQuality, String since) throws Exception {
		this.lockToBuild(progress);
		try {
			return this.checkBuilt(properties, exchange, progress, goal, isQuality, since);
		} finally {
			this.building.unlock();
		}
	}

	/**
	 * Checks the application, while {@link #building} is held.
	 */
	private Outcome checkBuilt(Map<String, String> properties,
			io.modelcontextprotocol.server.McpSyncServerExchange exchange, Consumer<String> progress, String goal,
			boolean isQuality, String since) throws Exception {
		Project project = Project.find(this.folder);

		// Measured afresh, so only this run's tests count
		Map<String, String> environment = Map.of();
		if (since != null) {
			Path measures = project.getFolder().resolve(COVERAGE_MEASURES).toAbsolutePath();
			Git.delete(measures);
			environment = Map.of(COVERAGE_FOLDER, measures.toString());
		}
		List<String> checked = new ArrayList<>();
		Outcome failed = this.components(List.of(ComponentServer.BUILD_TOOL, ComponentServer.TEST_TOOL), exchange,
				progress, checked);
		if (failed != null) {
			return status(failed, CHECK_FAILED);
		}

		// The back end, built and tested
		progress.accept("Building and testing the back end");
		List<String> arguments = new ArrayList<>(List.of("-B", goal));
		arguments.addAll(properties(properties));
		Run run = this.runTests(project, arguments, environment, progress);
		if (!run.isSuccess()) {
			return status(run.failure("Building or testing the back end failed"), CHECK_FAILED);
		}
		checked.add("the back end");
		String done = "built and tested " + String.join(", ", checked);

		// The quality of the code, with OfficeBuild's rules, formatting the front end first
		if (isQuality) {
			progress.accept("Checking the quality of the code");
			// Every module checked, so each problem is given at once
			List<String> quality = new ArrayList<>(List.of("-B", "--fail-at-end", PLUGIN + ":quality"));
			quality.addAll(properties(properties));
			Run checkedQuality = this.run(project, quality, Map.of(), progress);
			if (!checkedQuality.isSuccess()) {
				return status(checkedQuality.failure("The tests passed, but the quality of the code did not. Fix each"
						+ " problem, as the rules can not be changed or turned off"), QUALITY_FAILED);
			}
			done += ", and checked the quality of the code";
		}
		Map<String, Object> details = new LinkedHashMap<>();
		details.put(STATUS, CHECKED);
		details.put("checked", checked);
		String measured = "";
		if (isQuality) {
			Map<String, Object> security = this.security(project, progress);
			details.put("security", security);
			measured += found(security);
		}
		if (since != null) {
			Map<String, Object> coverage = this.coverage(project, since, environment, progress);
			details.put("coverage", coverage);
			if ("measured".equals(coverage.get(STATUS))) {
				measured += " The tests ran " + figure(coverage.get("backEnd")) + " of the back end's changed lines, and "
						+ figure(coverage.get("frontEnd")) + " of the front end's.";
			}
		}
		return new Outcome(true, "Checked " + project.getApplication() + ": " + done + ". Everything passed."
				+ measured, details);
	}

	/**
	 * Works out how many of the lines changed since a commit the tests ran.
	 */
	private Map<String, Object> coverage(Project project, String since, Map<String, String> environment,
			Consumer<String> progress) throws Exception {
		progress.accept("Measuring how much of the change the tests ran");
		Run run = this.run(project, List.of("-B", PLUGIN + ":coverage", "-Dofficebuild.since=" + since), environment,
				progress);
		for (String line : run.lines) {
			int index = line.indexOf(COVERAGE_ANSWER);
			if (index >= 0) {
				try {
					@SuppressWarnings("unchecked")
					Map<String, Object> read = mapper.readValue(line.substring(index + COVERAGE_ANSWER.length()), Map.class);
					return read;
				} catch (RuntimeException ex) {
					break;
				}
			}
		}
		return Map.of(STATUS, "not_measured", "message", "What the tests ran could not be worked out");
	}

	/**
	 * Runs the security tools that are not AI, answering their findings, each
	 * with its severity, never failing the check, as which must be fixed is
	 * decided by what checks.
	 */
	private Map<String, Object> security(Project project, Consumer<String> progress) throws Exception {
		progress.accept("Looking for security issues with tools");
		Run run = this.run(project, List.of("-B", PLUGIN + ":security"), Map.of(), progress);
		for (String line : run.lines) {
			int index = line.indexOf(SECURITY_ANSWER);
			if (index >= 0) {
				try {
					@SuppressWarnings("unchecked")
					Map<String, Object> read = mapper.readValue(line.substring(index + SECURITY_ANSWER.length()), Map.class);
					return read;
				} catch (RuntimeException ex) {
					break;
				}
			}
		}
		return Map.of(STATUS, "not_scanned", "message", "The security tools could not run");
	}

	/**
	 * What the security tools found, in plain words, given the AI to fix.
	 */
	private static String found(Map<String, Object> security) {
		if (!(security.get("findings") instanceof List<?> findings)) {
			return " The security tools could not run.";
		}
		if (findings.isEmpty()) {
			return " The security tools found nothing.";
		}
		StringBuilder found = new StringBuilder(" The security tools found " + findings.size() + " issues:");
		for (Object finding : findings.subList(0, Math.min(MOST_FINDINGS, findings.size()))) {
			if (finding instanceof Map<?, ?> each) {
				found.append("\n").append(each.get("severity")).append(" ").append(each.get("file")).append(":")
						.append(each.get("line")).append(" ").append(each.get("message"));
			}
		}
		if (findings.size() > MOST_FINDINGS) {
			found.append("\nAnd ").append(findings.size() - MOST_FINDINGS).append(" more");
		}
		return found.toString();
	}

	private static String figure(Object figure) {
		if (figure instanceof Map<?, ?> map) {
			return map.get("covered") + " of " + map.get("lines");
		}
		return "none";
	}

	/**
	 * <p>
	 * Checks the tests as they are now against the code of an earlier commit,
	 * so shows whether they test what changed since. Every test passing there,
	 * <code>checked</code>, means they test nothing of it.
	 * <p>
	 * It is checked in a folder of its own, a Git worktree of the commit, with
	 * <code>tests</code> as it is now, committed or not, so the project is left
	 * as it is. The back end is verified, never installed, so what is installed
	 * stays the project's own.
	 *
	 * @param before     Commit, or other revision, holding the earlier code.
	 * @param properties Build properties.
	 * @param exchange   Exchange with the agent's client, or <code>null</code>.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the status <code>checked</code>,
	 *         <code>check_failed</code>, or <code>not_checked</code> when the
	 *         folder to check in could not be made.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome checkBefore(String before, Map<String, String> properties,
			io.modelcontextprotocol.server.McpSyncServerExchange exchange, Consumer<String> progress)
			throws Exception {
		Project.find(this.folder);
		if ((before == null) || !REVISION.matcher(before).matches()) {
			return notChecked("Give the commit holding the earlier code");
		}
		this.stopToBuild(progress);
		this.building.lock();
		Path there = Files.createTempDirectory("officebuild-before-");
		try {
			progress.accept("Making the code of " + before + " to check the tests against");
			Git.Result added = Git.run(this.folder, "worktree", "add", "--detach", "--quiet", there.toString(), before);
			if (!added.isSuccess()) {
				return notChecked("The code of " + before + " could not be made: " + added.output());
			}
			try {
				copyTests(this.folder, there);
				List<String> problems = new ArrayList<>();
				List<ComponentServer> components = this.starter.start(there, problems);
				try {
					if (!problems.isEmpty()) {
						return notChecked(String.join("\n", problems));
					}
					OfficeBuildTools tools = new OfficeBuildTools(there, this.maven, this.passwords, components, List.of())
							.testProgress(this.testProgress, TestProgress.BEFORE);
					Outcome outcome = tools.check(properties, exchange, progress, "verify", false, null);
					if (outcome.isSuccess()) {
						return new Outcome(true, "Every test passed against the code of " + before
								+ ", so the tests test nothing changed since", Map.of(STATUS, CHECKED));
					}
					return status(new Outcome(false, "Against the code of " + before + ": " + outcome.getMessage(),
							outcome.getDetails()), CHECK_FAILED);
				} finally {
					components.forEach(ComponentServer::close);
				}
			} finally {
				Git.run(this.folder, "worktree", "remove", "--force", there.toString());
			}
		} finally {
			Git.delete(there);
			this.building.unlock();
		}
	}

	/**
	 * Start of the line <code>officebuild:schema</code> answers.
	 */
	static final String SCHEMA_ANSWER = "OFFICEBUILD_SCHEMA ";

	/**
	 * Start of the line <code>officebuild:history</code> answers.
	 */
	static final String HISTORY_ANSWER = "OFFICEBUILD_HISTORY ";

	/**
	 * Folder of the database's migrations in the back end.
	 */
	static final String MIGRATIONS = "src/main/resources/db/migration";

	/**
	 * <p>
	 * Checks the migrations of the project as it is now can be applied while
	 * the code of an earlier commit, the one that is live, keeps running, as
	 * <code>officebuild:schema</code> answers.
	 * <p>
	 * It is checked in a folder of its own, a Git worktree of the commit, so its
	 * class path holds the live code's entities and the migrations it went live
	 * with. The project is left as it is. Only OfficeAssistant runs it, as a
	 * release is checked, so it is never offered as a tool.
	 *
	 * @param live     Commit, or other revision, of the code that is live.
	 * @param history  File of the migrations applied to the database that is
	 *                 live, as <code>officebuild:history</code> answers them, or
	 *                 <code>null</code> when none beyond the live code's.
	 * @param progress Receives what is being done.
	 * @return {@link Outcome}, with its <code>status</code>: <code>checked</code>,
	 *         one of the fixed statuses of the migrations, or
	 *         <code>not_checked</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome checkSchema(String live, Path history, Consumer<String> progress) throws Exception {
		Project project = Project.find(this.folder);
		if ((live == null) || !REVISION.matcher(live).matches()) {
			return notChecked("Give the commit of the code that is live");
		}
		Path migrations = project.getFolder().resolve(project.getModule()).resolve(MIGRATIONS).normalize();
		Path there = Files.createTempDirectory("officebuild-live-");
		try {
			progress.accept("Making the code that is live to check the migrations against");
			Git.Result added = Git.run(this.folder, "worktree", "add", "--detach", "--quiet", there.toString(), live);
			if (!added.isSuccess()) {
				return notChecked("The code of " + live + " could not be made: " + added.output());
			}
			try {
				Project liveProject = Project.find(there);
				List<String> arguments = new ArrayList<>(List.of("-B", "-pl", liveProject.getModule(), "compile",
						PLUGIN + ":schema", "-Dofficebuild.releaseMigrations=" + migrations));
				if (history != null) {
					arguments.add("-Dofficebuild.history=" + history.toAbsolutePath());
				}
				Run run = this.run(liveProject, arguments, Map.of(), progress);
				Map<String, Object> answer = null;
				for (String line : run.lines) {
					int index = line.indexOf(SCHEMA_ANSWER);
					if (index >= 0) {
						@SuppressWarnings("unchecked")
						Map<String, Object> read = mapper.readValue(line.substring(index + SCHEMA_ANSWER.length()),
								Map.class);
						answer = read;
					}
				}
				if (answer == null) {
					return status(run.failure("The code that is live could not be built to check the migrations"),
							NOT_CHECKED);
				}
				Map<String, Object> details = new LinkedHashMap<>(answer);
				return CHECKED.equals(details.get(STATUS))
						? new Outcome(true, "The migrations can be applied while the code that is live runs", details)
						: new Outcome(false, String.valueOf(details.get("message")), details);
			} finally {
				Git.run(this.folder, "worktree", "remove", "--force", there.toString());
			}
		} finally {
			Git.delete(there);
		}
	}

	/**
	 * Reads the migrations applied to the live application's database, only
	 * reading, as <code>officebuild:history</code> answers. Connecting to DSQL
	 * needs the full sign in.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the answer in its details.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome history(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("history", HISTORY_ANSWER, profile, properties, progress,
				(answer) -> "read".equals(answer.get(STATUS)) || "not_deployed".equals(answer.get(STATUS)),
				"Read the migrations applied to ", "Reading the migrations applied to ");
	}

	/**
	 * Answers that nothing was checked.
	 */
	private static Outcome notChecked(String message) {
		return new Outcome(false, message, Map.of(STATUS, NOT_CHECKED, "message", message));
	}

	/**
	 * Puts the project's <code>tests</code>, as they are now, committed or not,
	 * in place of those of the other folder. What Git ignores, such as installed
	 * packages, is left out.
	 */
	static void copyTests(Path from, Path to) throws Exception {
		Git.delete(to.resolve(TESTS));
		Git.Result listed = Git.run(from, "ls-files", "--cached", "--others", "--exclude-standard", "-z", "--", TESTS);
		if (!listed.isSuccess()) {
			throw new IllegalStateException("The tests could not be listed: " + listed.output());
		}
		for (String file : listed.output().split("\0")) {
			Path source = from.resolve(file);
			if (file.isEmpty() || !Files.isRegularFile(source)) {
				continue; // removed, though not yet from Git
			}
			Path target = to.resolve(file);
			Files.createDirectories(target.getParent());
			Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/**
	 * Runs steps of the agreement on every component, in order, stopping at the
	 * first failure.
	 *
	 * @return {@link Outcome} of the failure, or <code>null</code> if all worked.
	 */
	private Outcome components(List<String> steps, io.modelcontextprotocol.server.McpSyncServerExchange exchange,
			Consumer<String> progress, List<String> built) {
		this.building.lock();
		try {
			return this.componentsBuilt(steps, exchange, progress, built);
		} finally {
			this.building.unlock();
		}
	}

	/**
	 * Has each component's MCP server take the steps, once building is held.
	 */
	private Outcome componentsBuilt(List<String> steps, io.modelcontextprotocol.server.McpSyncServerExchange exchange,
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
		this.stopToBuild(progress);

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
		details.put("unanswered", unanswered(project));
		return new Outcome(true, "Deployed " + project.getApplication()
				+ ((address != null) ? ". It is at " + address : ""), details);
	}

	/**
	 * Adds a user to the deployed application, or sets a new password for one,
	 * with the password the person typed in a page of their own, such as
	 * OfficeAssistant's. The password reaches Maven only through its
	 * environment, never its command line, and is never written down.
	 *
	 * @param username        User name.
	 * @param password        Password.
	 * @param isAdministrator Whether an administrator.
	 * @param profile         AWS profile to sign in with, or <code>null</code>.
	 * @param properties      Build properties, such as
	 *                        <code>officebuild.emulatorPort</code>.
	 * @param progress        Receives what is being done.
	 * @return {@link Outcome}.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome addUser(String username, String password, boolean isAdministrator, String profile,
			Map<String, String> properties, Consumer<String> progress) throws Exception {
		if ((username == null) || username.isBlank()) {
			return new Outcome(false, "A user name is needed", Map.of(STATUS, "no_username"));
		}
		if ((password == null) || (password.length() < MINIMUM_PASSWORD_LENGTH)) {
			return new Outcome(false, "Use at least " + MINIMUM_PASSWORD_LENGTH + " characters",
					Map.of(STATUS, "weak_password"));
		}
		Project project = Project.find(this.folder);
		Map<String, String> environment = new LinkedHashMap<>();
		environment.put("OFFICECLOUD_USER_USERNAME", username);
		environment.put("OFFICECLOUD_USER_PASSWORD", password);
		environment.put("OFFICECLOUD_USER_ADMINISTRATOR", isAdministrator ? "yes" : "no");
		List<String> arguments = new ArrayList<>(List.of("-B", "-pl", project.getModule(), PLUGIN + ":user"));
		arguments.addAll(profile(profile));
		arguments.addAll(properties(properties));
		Run run = this.run(project, arguments, environment, progress);
		return run.isSuccess()
				? new Outcome(true, "User " + username + " can now sign in"
						+ (isAdministrator ? ", as an administrator" : ""), Map.of(STATUS, "added"))
				: status(run.failure("Adding user " + username + " failed"), "failed");
	}

	/**
	 * Obtains what deploying asked, but was not answered, so is still to do,
	 * such as <code>administrator.password</code>.
	 */
	private static List<String> unanswered(Project project) {
		try {
			List<String> names = new ArrayList<>();
			for (tools.jackson.databind.JsonNode name : mapper
					.readTree(Files.readString(project.getDeployedFile("production"))).path("Unanswered")) {
				names.add(name.asString());
			}
			return names;
		} catch (Exception ex) {
			return List.of();
		}
	}

	/**
	 * Pushes a branch to the application's CodeCommit repository,
	 * <code>main</code> unless <code>officebuild.branch</code> says otherwise,
	 * or deletes it given <code>officebuild.delete</code>.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code> for
	 *                   AWS's usual credentials.
	 * @param properties Build properties, such as
	 *                   <code>officebuild.emulatorPort</code>.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with its <code>status</code>: <code>pushed</code>,
	 *         <code>deleted</code>, <code>not_connected</code>, <code>gone</code>,
	 *         <code>rejected</code> or <code>failed</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome push(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		Project project = Project.find(this.folder);
		List<String> arguments = new ArrayList<>(List.of("-B", "-pl", project.getModule(), PLUGIN + ":push"));
		arguments.addAll(profile(profile));
		arguments.addAll(properties(properties));
		Run run = this.run(project, arguments, Map.of(), progress);
		Map<String, Object> answer = null;
		for (String line : run.lines) {
			int index = line.indexOf(PUSH_ANSWER);
			if (index >= 0) {
				@SuppressWarnings("unchecked")
				Map<String, Object> read = mapper.readValue(line.substring(index + PUSH_ANSWER.length()), Map.class);
				answer = read;
			}
		}
		if (answer == null) {
			return status(run.failure("Pushing " + project.getApplication() + " failed"), "failed");
		}
		Map<String, Object> details = new LinkedHashMap<>(answer);
		if ("pushed".equals(details.get(STATUS))) {
			return new Outcome(true, "Pushed " + project.getApplication(), details);
		} else if ("deleted".equals(details.get(STATUS))) {
			return new Outcome(true, "Deleted the branch of " + project.getApplication(), details);
		}
		return new Outcome(false, String.valueOf(details.get("message")), details);
	}

	/**
	 * <p>
	 * Removes the application from AWS for good, as
	 * <code>officebuild:destroy</code> answers. Without
	 * <code>officebuild.confirm</code> naming the application, it only finds
	 * what would be removed, answering <code>confirm_needed</code>.
	 * <p>
	 * Only for OfficeAssistant to run as the person presses. Never offered as a
	 * tool, so the AI can never remove the application.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties, such as <code>officebuild.confirm</code>
	 *                   and <code>officebuild.deleteRepository</code>.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the answer in its details.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome destroy(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("destroy", DESTROY_ANSWER, profile, properties, progress,
				(answer) -> List.of("removed", "confirm_needed", "nothing_found").contains(answer.get(STATUS)),
				"Took down ", "Taking down ");
	}

	/**
	 * Reads the application's operations stack and its pipeline's run, and with
	 * <code>officebuild.setUp</code> makes or upgrades it, starts a run with
	 * <code>officebuild.startRun</code>, or follows a commit's run with
	 * <code>officebuild.commit</code>, as <code>officebuild:operations</code>
	 * answers.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the answer in its details.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome operations(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("operations", OPERATIONS_ANSWER, profile, properties, progress, (answer) -> !answer
				.containsKey("message"), "Read the operations of ", "The operations of ");
	}

	/**
	 * Fetches <code>main</code>, or <code>officebuild.branch</code>, from the
	 * application's CodeCommit repository, as <code>officebuild:fetch</code>
	 * answers.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the answer in its details.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome fetch(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("fetch", FETCH_ANSWER, profile, properties, progress,
				(answer) -> "fetched".equals(answer.get(STATUS)) || "not_found".equals(answer.get(STATUS)),
				"Fetched the code of ", "Fetching the code of ");
	}

	/**
	 * Reads what is deployed of the application, as
	 * <code>officebuild:deployed</code> answers.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties, such as <code>officebuild.asks</code>.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the answer in its details.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome deployed(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("deployed", DEPLOYED_ANSWER, profile, properties, progress,
				(answer) -> "deployed".equals(answer.get(STATUS)) || "not_deployed".equals(answer.get(STATUS)),
				"Read what is deployed of ", "Reading what is deployed of ");
	}

	/**
	 * Runs a goal answering one line of JSON.
	 *
	 * @param goal      Goal.
	 * @param start     Start of its answer's line.
	 * @param isSuccess Whether the answer is a success.
	 * @param done      Start of the message when it succeeds.
	 * @param failing   Start of the message when it gives no answer.
	 */
	private Outcome answered(String goal, String start, String profile, Map<String, String> properties,
			Consumer<String> progress, java.util.function.Predicate<Map<String, Object>> isSuccess, String done,
			String failing) throws Exception {
		return this.answered(goal, start, profile, properties, Map.of(), progress, isSuccess, done, failing);
	}

	/**
	 * Runs a goal answering one line, with its environment.
	 */
	private Outcome answered(String goal, String start, String profile, Map<String, String> properties,
			Map<String, String> environment, Consumer<String> progress,
			java.util.function.Predicate<Map<String, Object>> isSuccess, String done, String failing)
			throws Exception {
		Project project = Project.find(this.folder);
		List<String> arguments = new ArrayList<>(List.of("-B", "-pl", project.getModule(), PLUGIN + ":" + goal));
		arguments.addAll(profile(profile));
		arguments.addAll(properties(properties));
		Run run = this.run(project, arguments, environment, progress);
		Map<String, Object> answer = null;
		for (String line : run.lines) {
			int index = line.indexOf(start);
			if (index >= 0) {
				@SuppressWarnings("unchecked")
				Map<String, Object> read = mapper.readValue(line.substring(index + start.length()), Map.class);
				answer = read;
			}
		}
		if (answer == null) {
			return status(run.failure(failing + project.getApplication() + " failed"), "failed");
		}
		Map<String, Object> details = new LinkedHashMap<>(answer);
		return isSuccess.test(details) ? new Outcome(true, done + project.getApplication(), details)
				: new Outcome(false, String.valueOf(details.get("message")), details);
	}

	/**
	 * Lists each secret the application reads that the person gives, such as
	 * Google's client secret, and whether it is in AWS, as
	 * <code>officebuild:secrets</code> answers, never reading a value. For
	 * OfficeAssistant while the release goes live, never the AI. The application
	 * is built first.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with its <code>status</code>:
	 *         <code>secrets</code>, with its <code>needs</code>,
	 *         <code>others</code> and the count <code>missing</code>, or
	 *         <code>not_connected</code> or <code>failed</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome secrets(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("secrets", COMPONENT_ANSWER, profile, properties, progress,
				(answer) -> "secrets".equals(answer.get(STATUS)), "Read the secrets in AWS of ",
				"Reading the secrets in AWS of ");
	}

	/**
	 * Saves a secret or file the person gives straight to AWS, as
	 * <code>officebuild:provide-secret</code> answers, never through the AI and
	 * never kept on this computer. The secret goes to Maven in its environment,
	 * so is never on a command line. For OfficeAssistant while the release goes
	 * live, never the AI.
	 *
	 * @param component  Component whose need it is.
	 * @param need       Id of the need.
	 * @param secret     Secret the person typed, or <code>null</code> for a file.
	 * @param file       File the person gave, or <code>null</code> for a secret.
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with its <code>status</code>: <code>saved</code>,
	 *         <code>not_valid</code>, <code>not_secret</code>,
	 *         <code>not_read</code>, <code>not_connected</code> or
	 *         <code>failed</code>. Never the value.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome provideSecret(String component, String need, String secret, Path file, String profile,
			Map<String, String> properties, Consumer<String> progress) throws Exception {
		Map<String, String> given = new LinkedHashMap<>(properties);
		given.put("officebuild.name", component);
		given.put("officebuild.need", need);
		if (file != null) {
			given.put("officebuild.file", file.toAbsolutePath().toString());
		}
		Map<String, String> environment = (secret != null) ? Map.of("OFFICEBUILD_SECRET", secret) : Map.of();
		return this.answered("provide-secret", COMPONENT_ANSWER, profile, given, environment, progress,
				(answer) -> "saved".equals(answer.get(STATUS)), "Saved the secret in AWS for ", "Saving the secret of ");
	}

	/**
	 * Chooses the domain the application is published at, as
	 * <code>officebuild:domain</code> answers, keeping it with the code. For
	 * OfficeAssistant at the first release, once the person is signed in to AWS,
	 * never the AI.
	 *
	 * @param domain     Domain, such as <code>bloom-shop.com</code>,
	 *                   <code>none</code> for the address CloudFront gives, or
	 *                   <code>null</code> to read the one kept.
	 * @param bring      Whether the person brings the domain, bought elsewhere.
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with its <code>status</code>: <code>ready</code>
	 *         with its <code>address</code>, <code>cloudfront</code>,
	 *         <code>name_servers</code> with its <code>nameServers</code>,
	 *         <code>not_bought</code>, <code>not_valid</code>,
	 *         <code>not_connected</code> or <code>failed</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome domain(String domain, boolean bring, String profile, Map<String, String> properties,
			Consumer<String> progress) throws Exception {
		Map<String, String> given = new LinkedHashMap<>(properties);
		if (domain != null) {
			given.put("officebuild.domain", domain);
		}
		given.put("officebuild.bring", String.valueOf(bring));
		return this.answered("domain", COMPONENT_ANSWER, profile, given, progress,
				(answer) -> "ready".equals(answer.get(STATUS)) || "cloudfront".equals(answer.get(STATUS)),
				"Chose the domain of ", "Choosing the domain of ");
	}

	/**
	 * Lists the ways the live application has of making an administrator, as
	 * <code>officebuild:sign-in-ways</code> answers: each with its
	 * <code>id</code> and <code>label</code>, and either the
	 * <code>signInAddress</code> to open in the web window or the
	 * <code>fields</code> to show on the page. None when it has no way of
	 * signing in. For OfficeAssistant, never the AI.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with its <code>status</code>: <code>ways</code>,
	 *         <code>not_deployed</code>, <code>not_connected</code> or
	 *         <code>failed</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome signInWays(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("sign-in-ways", COMPONENT_ANSWER, profile, properties, progress,
				(answer) -> "ways".equals(answer.get(STATUS)), "Read the ways of signing in to ",
				"Reading the ways of signing in to ");
	}

	/**
	 * Makes an administrator of the live application by one of its ways, as
	 * <code>officebuild:add-administrator</code> answers. The answers to its
	 * fields, and the cookies of the live application in the web window, go to
	 * Maven in its environment, so are never on a command line, and never pass
	 * through the AI. For OfficeAssistant, never the AI.
	 *
	 * @param way        Id of the way.
	 * @param answers    Answers to its fields, by name, or empty.
	 * @param cookies    Cookies of the live application in the web window, as a
	 *                   browser sends them, or <code>null</code>.
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with its <code>status</code>: <code>added</code>,
	 *         <code>not_signed_in</code>, <code>not_valid</code>,
	 *         <code>no_such_way</code>, <code>not_deployed</code>,
	 *         <code>not_connected</code> or <code>failed</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome addAdministrator(String way, Map<String, String> answers, String cookies, String profile,
			Map<String, String> properties, Consumer<String> progress) throws Exception {
		Map<String, String> given = new LinkedHashMap<>(properties);
		given.put("officebuild.way", way);
		Map<String, String> environment = new LinkedHashMap<>();
		environment.put("OFFICEBUILD_ADMINISTRATOR_ANSWERS",
				mapper.writeValueAsString((answers == null) ? Map.of() : answers));
		if (cookies != null) {
			environment.put("OFFICEBUILD_COOKIES", cookies);
		}
		return this.answered("add-administrator", COMPONENT_ANSWER, profile, given, environment, progress,
				(answer) -> "added".equals(answer.get(STATUS)), "Made an administrator of ",
				"Making an administrator of ");
	}

	/**
	 * Reads the account's costs and keeps them in the file
	 * <code>officebuild.costsFile</code> names, as
	 * <code>officebuild:costs</code> answers, for {@link #costs()} to read.
	 * Sign in fully, as a narrow role hides which sign up made the account.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with its <code>status</code>:
	 *         <code>billing_page</code>, <code>read</code>,
	 *         <code>no_budget</code>, <code>not_read</code>,
	 *         <code>not_connected</code> or <code>failed</code>.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome readCosts(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("costs", COSTS_ANSWER, profile, properties, progress,
				(answer) -> !answer.containsKey("message"), "Read the costs of the account of ",
				"Reading the costs of ");
	}

	/**
	 * Makes the read only role the AI looks at the account with, or brings it up
	 * to date, as <code>officebuild:investigate</code> answers.
	 *
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the answer in its details.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome investigate(String profile, Map<String, String> properties, Consumer<String> progress)
			throws Exception {
		return this.answered("investigate", INVESTIGATE_ANSWER, profile, properties, progress,
				(answer) -> "ready".equals(answer.get(STATUS)), "Ready to look into the account of ",
				"Making the read only role of ");
	}

	/**
	 * Start of the line <code>officebuild:administrator</code> answers.
	 */
	public static final String ADMINISTRATOR_ANSWER = "OFFICEBUILD_ADMINISTRATOR ";

	/**
	 * Makes the person's administrator user, in an account signed in to as its
	 * root user, as <code>officebuild:administrator</code> answers. The password
	 * is given in the environment, never on the command line.
	 *
	 * @param username   User name.
	 * @param password   Password the person chose.
	 * @param profile    AWS profile to sign in with, or <code>null</code>.
	 * @param properties Build properties.
	 * @param progress   Receives what is being done.
	 * @return {@link Outcome}, with the answer in its details.
	 * @throws Exception If fails to run Maven.
	 */
	public Outcome administrator(String username, String password, String profile, Map<String, String> properties,
			Consumer<String> progress) throws Exception {
		Map<String, String> environment = new LinkedHashMap<>();
		environment.put("OFFICEBUILD_ADMINISTRATOR_USERNAME", username);
		environment.put("OFFICEBUILD_ADMINISTRATOR_PASSWORD", password);
		Map<String, String> given = new LinkedHashMap<>(properties);
		given.put("officebuild.madeBy", "OfficeAssistant");
		return this.answered("administrator", ADMINISTRATOR_ANSWER, profile, given, environment, progress,
				(answer) -> "made".equals(answer.get(STATUS)), "Made the administrator " + username + " for ",
				"Making the administrator for ");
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

	private Run runTests(Project project, List<String> arguments, Map<String, String> environment,
			Consumer<String> progress) throws Exception {
		if (this.testProgress == null) {
			return this.run(project, arguments, environment, progress);
		}
		TestProgress.Run tests = this.testProgress.begin(this.testsKind);
		Map<String, String> testing = new java.util.HashMap<>(environment);
		testing.putAll(tests.environment());
		boolean isPassed = false;
		try {
			Run run = this.run(project, arguments, testing, progress, tests::line);
			isPassed = run.isSuccess();
			return run;
		} finally {
			tests.end(isPassed);
		}
	}

	/**
	 * Runs Maven.
	 */
	private Run run(Project project, List<String> arguments, Map<String, String> environment,
			Consumer<String> progress) throws Exception {
		return this.run(project, arguments, environment, progress, (line) -> {
		});
	}

	/**
	 * Runs Maven, giving each line to a listener.
	 */
	private Run run(Project project, List<String> arguments, Map<String, String> environment,
			Consumer<String> progress, Consumer<String> listener) throws Exception {
		List<String> lines = new ArrayList<>();
		int exit;
		this.building.lock();
		try {
			if (arguments.stream().anyMatch(BUILDING::contains)) {
				Git.delete(project.getFolder().resolve(project.getModule()).resolve(BUILT_MIGRATIONS).normalize());
			}
			exit = this.maven.run(project.getFolder(), arguments, environment, (line) -> {
				lines.add(line);
				listener.accept(line);
				if (line.startsWith("[INFO] ")) {
					String message = line.substring("[INFO] ".length());
					if (!message.isBlank() && ROUTINE.stream().noneMatch(message::startsWith)
							&& !SUMMARY.matcher(message).matches()) {
						progress.accept(message);
					}
				}
			});
		} finally {
			this.building.unlock();
		}
		return new Run(exit, lines);
	}

}
