package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tests <code>officebuild_mcp</code> coordinating a component's MCP server,
 * started as a real child process.
 *
 * @author Daniel Sagenschneider
 */
public class CoordinateTest {

	@TempDir
	Path folder;

	private ChildServer web;

	private PasswordPage passwords;

	private final List<List<String>> mavenRuns = new ArrayList<>();

	private int mavenExit = 0;

	/**
	 * Problems the quality goal finds.
	 */
	private final List<String> qualityProblems = new ArrayList<>();

	/**
	 * What the security tools answer.
	 */
	private String securityAnswer = "{\"status\":\"scanned\",\"findings\":[]}";

	private final List<Map<String, String>> mavenEnvironments = new ArrayList<>();

	private final List<String> progress = new ArrayList<>();

	/**
	 * The settings file, starting the stand in server with this JVM.
	 */
	static void settings(Path folder) throws Exception {
		String java = ProcessHandle.current().info().command().orElse("java");
		String classPath = System.getProperty("java.class.path").replace("\\", "\\\\").replace("\"", "\\\"");
		Files.createDirectories(folder.resolve("web"));
		Files.writeString(folder.resolve(Components.SETTINGS_FILE),
				"{\"components\":[{\"name\":\"web\",\"folder\":\"web\",\"server\":{\"command\":\"" + java.replace("\\", "\\\\")
						+ "\",\"args\":[\"-cp\",\"" + classPath + "\",\"" + StubComponentServer.class.getName()
						+ "\",\"${folder}\"]}}]}");
	}

	@BeforeEach
	public void start() throws Exception {
		ProjectTest.backAndFront(this.folder);
		settings(this.folder);
		List<Components.Component> components = Components.read(this.folder);
		this.web = ChildServer.start(components.get(0), new JacksonMcpJsonMapper(JsonMapper.builder().build()));
		this.passwords = new PasswordPage();
	}

	@AfterEach
	public void stop() {
		this.web.close();
		this.passwords.close();
	}

	private OfficeBuildTools tools(List<ComponentServer> components, List<String> problems) {
		return new OfficeBuildTools(this.folder, (directory, arguments, environment, output) -> {
			this.mavenRuns.add(arguments);
			this.mavenEnvironments.add(environment);
			if (arguments.contains(OfficeBuildTools.PLUGIN + ":coverage")) {
				output.accept("[INFO] OFFICEBUILD_COVERAGE {\"status\":\"measured\",\"backEnd\":{\"lines\":10,"
						+ "\"covered\":8},\"frontEnd\":{\"lines\":4,\"covered\":1}}");
				return 0;
			}
			if (arguments.contains(OfficeBuildTools.PLUGIN + ":security")) {
				output.accept("[INFO] OFFICEBUILD_SECURITY " + this.securityAnswer);
				return 0;
			}
			if (arguments.contains(OfficeBuildTools.PLUGIN + ":quality")) {
				this.qualityProblems.forEach((problem) -> output.accept("[ERROR] " + problem));
				return this.qualityProblems.isEmpty() ? 0 : 1;
			}
			output.accept("[INFO] Application is at https://d1.cloudfront.net");
			return this.mavenExit;
		}, this.passwords, components, problems);
	}

	private List<String> calls() throws Exception {
		Path calls = this.folder.resolve("web/calls.txt");
		return Files.exists(calls) ? Files.readAllLines(calls) : List.of();
	}

	@Test
	public void readsComponents() throws Exception {
		Components.Component web = Components.read(this.folder).get(0);
		assertEquals("web", web.getName());
		assertEquals(this.folder.resolve("web"), web.getFolder());
		assertEquals(this.folder.resolve("web").toString(), web.getArguments().get(3), "${folder} given");
		assertEquals(List.of(), Components.read(this.folder.resolve("web")), "No settings, no components");

		Files.writeString(this.folder.resolve(Components.SETTINGS_FILE),
				"{\"components\":[{\"name\":\"web\",\"folder\":\"../outside\",\"server\":{\"command\":\"x\"}}]}");
		assertThrows(IllegalArgumentException.class, () -> Components.read(this.folder), "Only in the project");
	}

	@Test
	public void toolsPassedThroughByComponent() throws Exception {
		List<String> names = OfficeBuildMcp.passThrough(this.web).stream()
				.map((specification) -> specification.tool().name()).toList();
		assertEquals(List.of("web.greet"), names, "Only the agreement's tools left out");

		McpSchema.CallToolResult greeted = OfficeBuildMcp.passThrough(this.web).get(0).callHandler().apply(null,
				McpSchema.CallToolRequest.builder().name("web.greet").arguments(Map.of()).build());
		assertEquals("Hello from the component", ComponentServer.text(greeted));
	}

	@Test
	public void checkBuildsAndTestsInOrder() throws Exception {
		OfficeBuildTools.Outcome outcome = tools(List.of(this.web), List.of()).check(Map.of(), null,
				this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("Checked shop: built and tested web, the back end, and checked the quality of the code."
				+ " Everything passed. The security tools found nothing.", outcome.getMessage());
		assertEquals("checked", outcome.getDetails().get("status"));
		assertEquals(Map.of("status", "scanned", "findings", List.of()), outcome.getDetails().get("security"));

		// The component built then tested, before the back end built and tested, then the quality of the code
		assertEquals(List.of(ComponentServer.BUILD_TOOL, ComponentServer.TEST_TOOL), calls());
		assertEquals(List.of(List.of("-B", "install"), List.of("-B", "--fail-at-end", OfficeBuildTools.PLUGIN + ":quality"),
				List.of("-B", OfficeBuildTools.PLUGIN + ":security")), this.mavenRuns,
				"Back end with its tests, then the quality of the code, then the security tools");
		assertTrue(this.progress.contains("web: working on " + ComponentServer.BUILD_TOOL), this.progress.toString());
	}

	@Test
	public void checkStopsAtFirstFailure() throws Exception {
		Files.writeString(this.folder.resolve("web/fail-build"), "");
		OfficeBuildTools.Outcome outcome = tools(List.of(this.web), List.of()).check(Map.of(), null,
				this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("Building web failed: src/App.tsx: Unexpected token", outcome.getMessage());
		assertEquals("check_failed", outcome.getDetails().get("status"));
		assertEquals(List.of(ComponentServer.BUILD_TOOL), calls(), "Not tested");
		assertEquals(List.of(), this.mavenRuns, "Back end not built");
	}

	@Test
	public void checkFailsWhenBackEndFails() throws Exception {
		this.mavenExit = 1;
		OfficeBuildTools.Outcome outcome = tools(List.of(this.web), List.of()).check(Map.of(), null,
				this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("check_failed", outcome.getDetails().get("status"));
		assertEquals(List.of(List.of("-B", "install")), this.mavenRuns, "Back end built and tested");
	}

	@Test
	public void checkFailsWhenTheQualityOfTheCodeFails() throws Exception {
		this.qualityProblems.add("app/src/main/java/app/Orders.java:5 UnusedPrivateField: Avoid unused private"
				+ " fields such as 'unused'.");
		this.qualityProblems.add("web/src/api.ts:2 eqeqeq: Expected '===' and instead saw '=='.");
		OfficeBuildTools.Outcome outcome = tools(List.of(this.web), List.of()).check(Map.of(), null,
				this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("quality_failed", outcome.getDetails().get("status"));
		assertEquals("The tests passed, but the quality of the code did not. Fix each problem, as the rules can not"
				+ " be changed or turned off: " + String.join("\n", this.qualityProblems), outcome.getMessage());
		assertTrue(this.progress.contains("Checking the quality of the code"), this.progress.toString());
	}

	@Test
	public void checkMeasuresHowMuchOfTheChangeTheTestsRan() throws Exception {
		Path measures = this.folder.resolve("target/officebuild/coverage");
		Files.createDirectories(measures);
		Files.writeString(measures.resolve("backend.exec"), "from an earlier run");
		OfficeBuildTools.Outcome outcome = tools(List.of(this.web), List.of()).check(true, "abc123", Map.of(), null,
				this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("Checked shop: built and tested web, the back end, and checked the quality of the code."
				+ " Everything passed. The security tools found nothing. The tests ran 8 of 10 of the back end's changed lines, and 1 of 4 of the front"
				+ " end's.", outcome.getMessage());
		assertEquals(Map.of("status", "measured", "backEnd", Map.of("lines", 10, "covered", 8), "frontEnd",
				Map.of("lines", 4, "covered", 1)), outcome.getDetails().get("coverage"));
		assertFalse(Files.exists(measures), "Measured afresh");

		// The tests measured, then the change's lines worked out from them
		assertEquals(List.of(List.of("-B", "install"),
				List.of("-B", "--fail-at-end", OfficeBuildTools.PLUGIN + ":quality"),
				List.of("-B", OfficeBuildTools.PLUGIN + ":security"),
				List.of("-B", OfficeBuildTools.PLUGIN + ":coverage", "-Dofficebuild.since=abc123")), this.mavenRuns);
		Map<String, String> measuring = Map.of("OFFICEBUILD_COVERAGE", measures.toAbsolutePath().toString());
		assertEquals(List.of(measuring, Map.of(), Map.of(), measuring), this.mavenEnvironments);

		// Only a commit
		OfficeBuildTools.Outcome refused = tools(List.of(this.web), List.of()).check(true, "--output=x", Map.of(),
				null, this.progress::add);
		assertFalse(refused.isSuccess());
		assertEquals(4, this.mavenRuns.size(), "Nothing run");
	}

	@Test
	public void checkAnswersWhatTheSecurityToolsFound() throws Exception {
		this.securityAnswer = "{\"status\":\"scanned\",\"findings\":[{\"source\":\"secrets\",\"rule\":"
				+ "\"aws_access_key\",\"file\":\"app/Keys.java\",\"line\":2,\"severity\":\"critical\","
				+ "\"message\":\"An AWS access key is in the code\"}]}";
		OfficeBuildTools.Outcome outcome = tools(List.of(this.web), List.of()).check(Map.of(), null,
				this.progress::add);
		assertTrue(outcome.isSuccess(), "Which must be fixed is decided by what checks");
		assertTrue(outcome.getMessage().endsWith(" The security tools found 1 issues:\ncritical app/Keys.java:2 An AWS"
				+ " access key is in the code"), outcome.getMessage());
		assertTrue(this.progress.contains("Looking for security issues with tools"), this.progress.toString());

		// Could not run
		this.securityAnswer = "nothing";
		outcome = tools(List.of(this.web), List.of()).check(Map.of(), null, this.progress::add);
		assertEquals(Map.of("status", "not_scanned", "message", "The security tools could not run"),
				outcome.getDetails().get("security"));
	}

	@Test
	public void checksWithoutTheQualityOfTheCode() throws Exception {
		this.qualityProblems.add("web/src/api.ts:2 eqeqeq: Expected '===' and instead saw '=='.");
		OfficeBuildTools.Outcome outcome = tools(List.of(this.web), List.of()).check(false, Map.of(), null,
				this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("Checked shop: built and tested web, the back end. Everything passed.", outcome.getMessage());
		assertEquals(List.of(List.of("-B", "install")), this.mavenRuns, "Quality not checked");
	}

	@Test
	public void deployBuildsComponentsFirst() throws Exception {
		OfficeBuildTools.Outcome deployed = tools(List.of(this.web), List.of()).deploy(null, null, Map.of(), null,
				this.progress::add);
		assertTrue(deployed.isSuccess(), deployed.getMessage());
		assertEquals(List.of(ComponentServer.BUILD_TOOL), calls(), "Built, not tested");
		assertEquals(2, this.mavenRuns.size(), "Back end built, then deployed");

		// A failing build deploys nothing
		Files.delete(this.folder.resolve("web/calls.txt"));
		this.mavenRuns.clear();
		Files.writeString(this.folder.resolve("web/fail-build"), "");
		OfficeBuildTools.Outcome failed = tools(List.of(this.web), List.of()).deploy(null, null, Map.of(), null,
				this.progress::add);
		assertEquals("Building web failed: src/App.tsx: Unexpected token, so nothing was deployed", failed.getMessage());
		assertEquals(List.of(), this.mavenRuns);
	}

	@Test
	public void checkSaysWhatCouldNotStart() throws Exception {
		OfficeBuildTools.Outcome outcome = tools(List.of(), List.of("The MCP server of web could not be started"))
				.check(Map.of(), null, this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("The MCP server of web could not be started", outcome.getMessage());
		assertEquals("check_failed", outcome.getDetails().get("status"));
		assertEquals(List.of(), this.mavenRuns);
	}

}
