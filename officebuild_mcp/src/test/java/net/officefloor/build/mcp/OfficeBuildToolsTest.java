package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the {@link OfficeBuildTools}, with Maven stood in for.
 *
 * @author Daniel Sagenschneider
 */
public class OfficeBuildToolsTest {

	private static final String PASSWORD = "first-admin-password";

	/**
	 * Maven stood in for, recording each run and answering as Maven would.
	 */
	private static class RecordedMaven implements Maven {

		private final List<List<String>> arguments = new ArrayList<>();

		private final List<Map<String, String>> environments = new ArrayList<>();

		private final List<List<String>> outputs = new ArrayList<>();

		private final List<Integer> exits = new ArrayList<>();

		private RecordedMaven answer(int exit, String... output) {
			this.exits.add(exit);
			this.outputs.add(List.of(output));
			return this;
		}

		@Override
		public int run(Path folder, List<String> arguments, Map<String, String> environment,
				java.util.function.Consumer<String> output) {
			int run = this.arguments.size();
			this.arguments.add(arguments);
			this.environments.add(new LinkedHashMap<>(environment));
			List<String> lines = (run < this.outputs.size()) ? this.outputs.get(run) : List.of("[INFO] BUILD SUCCESS");
			lines.forEach(output);
			return (run < this.exits.size()) ? this.exits.get(run) : 0;
		}
	}

	@TempDir
	Path folder;

	private PasswordPage passwords;

	private final List<String> progress = new ArrayList<>();

	@BeforeEach
	public void project() throws Exception {
		ProjectTest.backAndFront(this.folder);
		this.passwords = new PasswordPage();
	}

	@AfterEach
	public void stop() {
		this.passwords.close();
	}

	@Test
	public void deploysAfterBuilding() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] Reactor Build Order:",
				"[INFO] Shop                                    [pom]", "[INFO] Installing /home/shop/pom.xml",
				"[INFO] Shop ............................ SUCCESS [  0.145 s]", "[INFO] BUILD SUCCESS").answer(0,
				"[INFO] --- officebuild:1.0.0:deploy (default-cli) @ app ---", "[INFO] Creating shop",
				"[INFO] Application is at https://d1.cloudfront.net", "[INFO] BUILD SUCCESS");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.deploy("check", null, Map.of("shop.email", "owner@example.com"),
				null, this.progress::add);

		// Built, then deployed by the module that deploys
		assertEquals(List.of("-B", "install", "-DskipTests", "-Dshop.email=owner@example.com"), maven.arguments.get(0));
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":deploy", "-Dofficebuild.profile=check",
				"-Dshop.email=owner@example.com"), maven.arguments.get(1));
		assertEquals(Map.of(), maven.environments.get(1), "No administrator asked for");

		// Told where it is
		assertTrue(outcome.isSuccess());
		assertEquals("Deployed shop. It is at https://d1.cloudfront.net", outcome.getMessage());
		assertEquals(Map.of("application", "shop", "region", "ap-southeast-2", "address", "https://d1.cloudfront.net"),
				outcome.getDetails());
		assertTrue(this.progress.contains("Creating shop"), "Progress shown");
		assertEquals(List.of("Creating shop", "Application is at https://d1.cloudfront.net"), this.progress,
				"Maven's routine lines left out");
	}

	@Test
	public void firstAdministratorPasswordTypedByPerson() throws Exception {
		RecordedMaven maven = new RecordedMaven();
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);

		// The agent's client cannot show the page, so the agent is told to
		OfficeBuildTools.Outcome ask = tools.deploy(null, "owner", Map.of(), (request) -> false, this.progress::add);
		assertFalse(ask.isSuccess());
		assertTrue(ask.getMessage().contains("Never ask them to say or type the password to you"), ask.getMessage());
		assertEquals(List.of(), maven.arguments, "Nothing run until the password is typed");
		URI page = URI.create((String) ask.getDetails().get("passwordPage"));

		// The person types it on the page
		assertEquals(200, PasswordPageTest.post(HttpClient.newHttpClient(), page, PASSWORD, PASSWORD).statusCode());

		// Deployed with it, given to Maven only as environment variables
		OfficeBuildTools.Outcome deployed = tools.deploy(null, "owner", Map.of(), (request) -> false,
				this.progress::add);
		assertTrue(deployed.isSuccess(), deployed.getMessage());
		assertEquals(Map.of("OFFICECLOUD_ADMINISTRATOR_USERNAME", "owner", "OFFICECLOUD_ADMINISTRATOR_PASSWORD",
				PASSWORD), maven.environments.get(1));
		assertEquals(Map.of(), maven.environments.get(0), "Not given to the build");
		maven.arguments.forEach((arguments) -> assertFalse(String.join(" ", arguments).contains(PASSWORD)));
		assertFalse(deployed.getMessage().contains(PASSWORD));

		// Forgotten once used, so a later deploy asks again
		assertFalse(tools.deploy(null, "owner", Map.of(), (request) -> false, this.progress::add).isSuccess());
	}

	@Test
	public void clientShowsPageThenWaits() throws Exception {
		RecordedMaven maven = new RecordedMaven();
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome added = tools.addUser("tester", true, null, Map.of(), (request) -> {
			// The client opened the page, and the person typed it
			PasswordPageTest.post(HttpClient.newHttpClient(), request.getAddress(), PASSWORD, PASSWORD);
			return true;
		}, this.progress::add);
		assertTrue(added.isSuccess(), added.getMessage());
		assertEquals("User tester can now sign in, as an administrator", added.getMessage());
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":user"), maven.arguments.get(0));
		assertEquals(Map.of("OFFICECLOUD_USER_USERNAME", "tester", "OFFICECLOUD_USER_PASSWORD", PASSWORD,
				"OFFICECLOUD_USER_ADMINISTRATOR", "yes"), maven.environments.get(0));
	}

	@Test
	public void failureGivesMavensErrors() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0).answer(1, "[INFO] Creating shop",
				"[ERROR] Failed to execute goal ...: Stack shop CREATE_FAILED", "[ERROR]   UserPool: Domain taken",
				"[ERROR] -> [Help 1]", "[ERROR] To see the full stack trace of the errors, re-run Maven with the -e switch.",
				"[ERROR] [Help 1] http://cwiki.apache.org/confluence/display/MAVEN/MojoFailureException");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.deploy(null, null, Map.of(), null, this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals(List.of("Failed to execute goal ...: Stack shop CREATE_FAILED", "UserPool: Domain taken"),
				outcome.getDetails().get("errors"));
		assertTrue(outcome.getMessage().startsWith("Deploying shop failed: "), outcome.getMessage());
	}

	@Test
	public void buildFailureDeploysNothing() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(1, "[ERROR] COMPILATION ERROR : Shop.java:[3,1] ';' expected");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.deploy(null, null, Map.of(), null, this.progress::add);
		assertFalse(outcome.isSuccess());
		assertTrue(outcome.getMessage().contains("so nothing was deployed"), outcome.getMessage());
		assertEquals(1, maven.arguments.size(), "Not deployed");
	}

	@Test
	public void buildsAndRemoves() throws Exception {
		RecordedMaven maven = new RecordedMaven();
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		assertEquals("Built shop, with its tests passing", tools.build(true, Map.of(), this.progress::add).getMessage());
		assertEquals(List.of("-B", "install"), maven.arguments.get(0));
		assertEquals("Removed shop from AWS", tools.destroy("check", this.progress::add).getMessage());
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":destroy", "-Dofficebuild.profile=check"),
				maven.arguments.get(1));
	}

}
