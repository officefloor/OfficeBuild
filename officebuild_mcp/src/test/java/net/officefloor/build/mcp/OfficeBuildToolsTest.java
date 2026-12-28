package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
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

		/**
		 * Each Maven left running, whether stopped.
		 */
		private final List<boolean[]> started = new ArrayList<>();

		@Override
		public Started start(Path folder, List<String> arguments, Map<String, String> environment,
				java.util.function.Consumer<String> output) {
			int run = this.arguments.size();
			this.arguments.add(arguments);
			this.environments.add(new LinkedHashMap<>(environment));
			boolean[] isStopped = new boolean[1];
			this.started.add(isStopped);
			(run < this.outputs.size() ? this.outputs.get(run) : List.<String>of()).forEach(output);
			return new Started() {

				@Override
				public boolean isAlive() {
					return !isStopped[0];
				}

				@Override
				public void stop() {
					isStopped[0] = true;
				}
			};
		}
	}

	@Test
	public void runsAfterBuilding() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0).answer(0, "[INFO] Starting AWS Emulator in Docker",
				"[INFO] [shop] Opened", "[INFO] OFFICEBUILD_RUN {\"status\":\"running\",\"address\":"
						+ "\"https://localhost:8443\",\"certificate\":\"/run/certificate.pem\"}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.run("change-2", "change-2/0003", "change-1/0007", Map.of(),
				this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("running", outcome.getDetails().get("status"));
		assertEquals("https://localhost:8443", outcome.getDetails().get("address"));
		assertEquals("/run/certificate.pem", outcome.getDetails().get("certificate"));

		// Built, then run with the prompt tried
		assertEquals(List.of("-B", "install", "-DskipTests"), maven.arguments.get(0));
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":run", "-Dofficebuild.change=change-2",
				"-Dofficebuild.prompt=change-2/0003", "-Dofficebuild.startedFrom=change-1/0007"),
				maven.arguments.get(1));
		assertTrue(this.progress.contains("Starting AWS Emulator in Docker"), this.progress.toString());
		assertFalse(this.progress.contains("[shop] Opened"), "The application's own lines are not progress");
		assertTrue(tools.isRunning());

		// Running again stops it first
		maven.answer(0).answer(0, "[INFO] OFFICEBUILD_RUN {\"status\":\"running\",\"address\":\"https://localhost:8443\"}");
		assertTrue(tools.run(null, null, null, Map.of(), this.progress::add).isSuccess());
		assertTrue(maven.started.get(0)[0], "Stopped first");
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":run"), maven.arguments.get(3));

		// Each request it answers recorded, as OfficeAssistant asks
		Path requests = this.folder.resolve(".release/requests.jsonl");
		tools.recordRequests(requests);
		maven.answer(0).answer(0, "[INFO] OFFICEBUILD_RUN {\"status\":\"running\",\"address\":\"https://localhost:8443\"}");
		assertTrue(tools.run(null, null, null, Map.of(), this.progress::add).isSuccess());
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":run",
				"-Dofficebuild.requests=" + requests.toAbsolutePath()), maven.arguments.get(5));

		// Stopped
		assertEquals("stopped", tools.stop().getDetails().get("status"));
		assertTrue(maven.started.get(2)[0]);
		assertFalse(tools.isRunning());
	}

	@Test
	public void keepsRunningUntilBuilt() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0).answer(0,
				"[INFO] OFFICEBUILD_RUN {\"status\":\"running\",\"address\":\"https://localhost:8443\"}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		assertTrue(tools.run(null, null, null, Map.of(), this.progress::add).isSuccess());

		// Looking at the application, or adding a component, leaves it running
		assertTrue(tools.isRunning(), "Running as the person left it, so the AI sees its window");

		// Building rewrites what it runs from, so stops it first
		this.progress.clear();
		assertTrue(tools.build(false, Map.of(), this.progress::add).isSuccess());
		assertTrue(maven.started.get(0)[0], "Stopped to build");
		assertFalse(tools.isRunning());
		assertEquals("Stopping the application, to build it", this.progress.get(0));

		// Not running, so nothing to stop
		this.progress.clear();
		assertTrue(tools.build(false, Map.of(), this.progress::add).isSuccess());
		assertFalse(this.progress.contains("Stopping the application, to build it"));
	}

	@Test
	public void stopWhileBuilding() throws Exception {

		// Maven holding its build until let go, counting builds at once
		java.util.concurrent.CountDownLatch building = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CountDownLatch letGo = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.atomic.AtomicInteger atOnce = new java.util.concurrent.atomic.AtomicInteger();
		java.util.concurrent.atomic.AtomicInteger most = new java.util.concurrent.atomic.AtomicInteger();
		List<List<String>> started = java.util.Collections.synchronizedList(new ArrayList<>());
		Maven maven = new Maven() {

			@Override
			public int run(Path folder, List<String> arguments, Map<String, String> environment,
					java.util.function.Consumer<String> output) throws InterruptedException {
				most.accumulateAndGet(atOnce.incrementAndGet(), Math::max);
				try {
					building.countDown();
					letGo.await();
					return 0;
				} finally {
					atOnce.decrementAndGet();
				}
			}

			@Override
			public Started start(Path folder, List<String> arguments, Map<String, String> environment,
					java.util.function.Consumer<String> output) {
				started.add(arguments);
				throw new IllegalStateException("Not started once stopped");
			}
		};
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newCachedThreadPool();
		try {
			java.util.concurrent.Future<OfficeBuildTools.Outcome> running = threads
					.submit(() -> tools.run(null, null, null, Map.of(), (message) -> {
					}));
			assertTrue(building.await(10, java.util.concurrent.TimeUnit.SECONDS));

			// The AI builds meanwhile, waiting for the run's build
			java.util.concurrent.Future<OfficeBuildTools.Outcome> build = threads
					.submit(() -> tools.build(false, Map.of(), (message) -> {
					}));

			// Stopping answers at once, without waiting for the build
			long start = System.currentTimeMillis();
			assertEquals("stopped", tools.stop().getDetails().get("status"));
			assertTrue((System.currentTimeMillis() - start) < 2000, "Answered at once");

			// Once built, it does not start
			letGo.countDown();
			OfficeBuildTools.Outcome outcome = running.get(10, java.util.concurrent.TimeUnit.SECONDS);
			assertFalse(outcome.isSuccess());
			assertEquals("stopped", outcome.getDetails().get("status"));
			assertTrue(build.get(10, java.util.concurrent.TimeUnit.SECONDS).isSuccess());
			assertEquals(List.of(), started, "Not started");
			assertEquals(1, most.get(), "Never two builds at once");
		} finally {
			letGo.countDown();
			threads.shutdownNow();
		}
	}

	/**
	 * Maven holding its first build until let go, recording what it is asked.
	 */
	private static class HeldMaven implements Maven {

		private final java.util.concurrent.CountDownLatch building = new java.util.concurrent.CountDownLatch(1);

		private final java.util.concurrent.CountDownLatch letGo = new java.util.concurrent.CountDownLatch(1);

		private final java.util.concurrent.atomic.AtomicInteger builds = new java.util.concurrent.atomic.AtomicInteger();

		private final java.util.concurrent.atomic.AtomicInteger starts = new java.util.concurrent.atomic.AtomicInteger();

		@Override
		public int run(Path folder, List<String> arguments, Map<String, String> environment,
				java.util.function.Consumer<String> output) throws InterruptedException {
			this.builds.incrementAndGet();
			this.building.countDown();
			this.letGo.await();
			return 0;
		}

		@Override
		public Started start(Path folder, List<String> arguments, Map<String, String> environment,
				java.util.function.Consumer<String> output) {
			this.starts.incrementAndGet();
			throw new IllegalStateException("Not started, as what it starts from is being built");
		}
	}

	@Test
	public void buildStopsWhatIsBeingStarted() throws Exception {
		HeldMaven maven = new HeldMaven();
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newCachedThreadPool();
		try {
			java.util.concurrent.Future<OfficeBuildTools.Outcome> running = threads
					.submit(() -> tools.run(null, null, null, Map.of(), (message) -> {
					}));
			assertTrue(maven.building.await(10, java.util.concurrent.TimeUnit.SECONDS));

			// The AI builds while the run is still building, so before anything runs
			java.util.concurrent.CountDownLatch told = new java.util.concurrent.CountDownLatch(1);
			java.util.concurrent.Future<OfficeBuildTools.Outcome> build = threads
					.submit(() -> tools.build(false, Map.of(), (message) -> {
						if ("Stopping the application, to build it".equals(message)) {
							told.countDown();
						}
					}));
			assertTrue(told.await(10, java.util.concurrent.TimeUnit.SECONDS), "Stops the one being started");
			while (tools.isBeingRun()) {
				Thread.sleep(10); // stopped just after it is told
			}
			maven.letGo.countDown();

			// Stopped, rather than failing as the build takes away what it starts from
			assertEquals("stopped",
					running.get(10, java.util.concurrent.TimeUnit.SECONDS).getDetails().get("status"));
			assertTrue(build.get(10, java.util.concurrent.TimeUnit.SECONDS).isSuccess());
			assertEquals(0, maven.starts.get(), "Never started");
		} finally {
			maven.letGo.countDown();
			threads.shutdownNow();
		}
	}

	@Test
	public void stoppedWhileWaitingBuildsNothing() throws Exception {
		HeldMaven maven = new HeldMaven();
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newCachedThreadPool();
		try {
			java.util.concurrent.Future<OfficeBuildTools.Outcome> build = threads
					.submit(() -> tools.build(false, Map.of(), (message) -> {
					}));
			assertTrue(maven.building.await(10, java.util.concurrent.TimeUnit.SECONDS));

			// Run while the AI builds, so waits for it, then is stopped
			java.util.concurrent.Future<OfficeBuildTools.Outcome> running = threads
					.submit(() -> tools.run(null, null, null, Map.of(), (message) -> {
					}));
			long end = System.currentTimeMillis() + 10_000;
			while (!tools.isBeingRun() && (System.currentTimeMillis() < end)) {
				Thread.sleep(10);
			}
			assertTrue(tools.isBeingRun());
			tools.stop();
			maven.letGo.countDown();
			assertEquals("stopped",
					running.get(10, java.util.concurrent.TimeUnit.SECONDS).getDetails().get("status"));
			assertTrue(build.get(10, java.util.concurrent.TimeUnit.SECONDS).isSuccess());
			assertEquals(1, maven.builds.get(), "Only the AI's build, as another would rewrite what a later run starts from");
			assertEquals(0, maven.starts.get(), "Never started");
		} finally {
			maven.letGo.countDown();
			threads.shutdownNow();
		}
	}

	@Test
	public void stopWhileStarting() throws Exception {

		// Maven built, and holding its start until let go
		java.util.concurrent.CountDownLatch starting = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CountDownLatch letGo = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean();
		Maven maven = new Maven() {

			@Override
			public int run(Path folder, List<String> arguments, Map<String, String> environment,
					java.util.function.Consumer<String> output) {
				return 0;
			}

			@Override
			public Started start(Path folder, List<String> arguments, Map<String, String> environment,
					java.util.function.Consumer<String> output) throws java.io.IOException {
				starting.countDown();
				try {
					letGo.await(10, java.util.concurrent.TimeUnit.SECONDS);
				} catch (InterruptedException ex) {
					throw new java.io.IOException(ex);
				}
				return new Started() {

					@Override
					public boolean isAlive() {
						return !stopped.get();
					}

					@Override
					public void stop() {
						stopped.set(true);
					}
				};
			}
		};
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newCachedThreadPool();
		try {
			java.util.concurrent.Future<OfficeBuildTools.Outcome> running = threads
					.submit(() -> tools.run(null, null, null, Map.of(), (message) -> {
					}));
			assertTrue(starting.await(10, java.util.concurrent.TimeUnit.SECONDS));

			// Stopped as it starts, so it stops what was started, never leaving it running
			java.util.concurrent.Future<OfficeBuildTools.Outcome> stopping = threads.submit(tools::stop);
			Thread.sleep(200);
			letGo.countDown();
			assertEquals("stopped", stopping.get(10, java.util.concurrent.TimeUnit.SECONDS).getDetails().get("status"));
			assertTrue(stopped.get(), "What started is stopped");
			assertEquals("stopped",
					running.get(10, java.util.concurrent.TimeUnit.SECONDS).getDetails().get("status"));
			assertFalse(tools.isRunning());
		} finally {
			letGo.countDown();
			threads.shutdownNow();
		}
	}

	@Test
	public void runGivesItsStatus() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0).answer(1, "[INFO] OFFICEBUILD_RUN {\"status\":"
				+ "\"seed_not_loaded\",\"message\":\"Seed data store-orders not loaded: Seed data orders.json key"
				+ " order-1 field total must be text\"}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.run(null, null, null, Map.of(), this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("seed_not_loaded", outcome.getDetails().get("status"));
		assertEquals("Seed data store-orders not loaded: Seed data orders.json key order-1 field total must be text",
				outcome.getMessage());
		assertTrue(maven.started.get(0)[0], "Stopped");
		assertFalse(tools.isRunning());
	}

	@Test
	public void runOnlyOnceBuilt() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(1, "[ERROR] COMPILATION ERROR : Shop.java:[3,1] ';' expected");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.run(null, null, null, Map.of(), this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("build_failed", outcome.getDetails().get("status"));
		assertTrue(outcome.getMessage().contains("';' expected"), outcome.getMessage());
		assertEquals(1, maven.arguments.size(), "Not run");
	}

	@Test
	public void buildsOnlyTheMigrationsThere() throws Exception {
		// A migration taken away, which Maven left built from before
		Path migrations = this.folder.resolve("app/src/main/resources/db/migration");
		Files.createDirectories(migrations);
		Files.writeString(migrations.resolve("V6__add_gift_card.sql"), "INSERT INTO product (id) VALUES ('4');");
		Path built = this.folder.resolve("app").resolve(OfficeBuildTools.BUILT_MIGRATIONS);
		Files.createDirectories(built);
		Files.writeString(built.resolve("V4__add_gift_card.sql"), "INSERT INTO product (id) VALUES ('4');");
		Files.writeString(built.resolve("V6__add_gift_card.sql"), "INSERT INTO product (id) VALUES ('4');");

		// Running only what was built leaves it, as nothing builds it again
		List<Boolean> isBuiltThere = new ArrayList<>();
		RecordedMaven maven = new RecordedMaven() {
			@Override
			public int run(Path folder, List<String> arguments, Map<String, String> environment,
					java.util.function.Consumer<String> output) {
				isBuiltThere.add(Files.exists(built.resolve("V4__add_gift_card.sql")));
				return super.run(folder, arguments, environment, output);
			}
		};
		maven.answer(0).answer(0, "[INFO] OFFICEBUILD_RUN {\"status\":\"running\",\"address\":\"https://localhost:8443\"}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		assertTrue(tools.run(null, null, null, Map.of(), this.progress::add).isSuccess());
		assertEquals(List.of(false), isBuiltThere, "Gone before Maven builds, so it is never run");
		assertTrue(Files.exists(migrations.resolve("V6__add_gift_card.sql")), "The migrations themselves kept");
		tools.stop();

		// Nor checked
		Files.createDirectories(built);
		Files.writeString(built.resolve("V4__add_gift_card.sql"), "INSERT INTO product (id) VALUES ('4');");
		assertTrue(tools.check(false, null, Map.of(), null, this.progress::add).isSuccess());
		assertEquals(List.of(false, false), isBuiltThere);
	}

	@Test
	public void usageAnswered() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_USAGE {\"status\":\"answered\","
				+ "\"rows\":[{\"usage\":\"page\",\"count(*)\":\"2\"}]}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.usage("filter ispresent(usage) | stats count(*) by usage", 7);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("[{\"usage\":\"page\",\"count(*)\":\"2\"}]", outcome.getMessage());
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":usage",
				"-Dofficebuild.query=filter ispresent(usage) | stats count(*) by usage", "-Dofficebuild.days=7"),
				maven.arguments.get(0));
	}

	@Test
	public void usageWhileNotRunning() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(1, "[INFO] OFFICEBUILD_USAGE {\"status\":\"not_run\","
				+ "\"message\":\"The application has not been run. Run it first\"}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords)
				.usage("fields @message", null);
		assertFalse(outcome.isSuccess());
		assertEquals("not_run", outcome.getDetails().get("status"));
		assertEquals("The application has not been run. Run it first", outcome.getMessage());
	}

	@Test
	public void costsOnTheBillingPage() throws Exception {
		Path file = this.folder.resolve("costs.json");
		Files.writeString(file, "{\"status\":\"billing_page\",\"address\":\"https://settings.aws.com/billing\","
				+ "\"read\":\"2026-12-15T09:00:00Z\"}");
		RecordedMaven maven = new RecordedMaven();
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).costsFile(file)
				.costs();
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("billing_page", outcome.getDetails().get("status"));
		assertEquals("https://settings.aws.com/billing", outcome.getDetails().get("address"));
		assertTrue(outcome.getMessage().contains("https://settings.aws.com/billing"), outcome.getMessage());
		assertEquals(0, maven.arguments.size(), "AWS never asked");
	}

	@Test
	public void costsOfTheBudget() throws Exception {
		Path file = this.folder.resolve("costs.json");
		RecordedMaven maven = new RecordedMaven();
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords).costsFile(file);
		for (String status : new String[] { "read", "no_budget" }) {
			Files.writeString(file, "{\"status\":\"" + status + "\",\"account\":\"123456789012\",\"spent\":\"3.22\"}");
			OfficeBuildTools.Outcome outcome = tools.costs();
			assertTrue(outcome.isSuccess(), outcome.getMessage());
			assertEquals(Map.of("status", status, "spent", "3.22"), outcome.getDetails(), "The account never given");
		}
		assertEquals(0, maven.arguments.size(), "AWS never asked");
	}

	@Test
	public void readsTheCosts() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_COSTS {\"status\":\"billing_page\","
				+ "\"address\":\"https://settings.aws.com/billing\",\"read\":\"2026-12-15T09:00:00Z\"}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).readCosts(null,
				Map.of("officebuild.costsFile", "/home/assistant/.officebuild/costs.json"), this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("billing_page", outcome.getDetails().get("status"));
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":costs",
				"-Dofficebuild.costsFile=/home/assistant/.officebuild/costs.json"), maven.arguments.get(0));
	}

	@Test
	public void readingTheCostsNotConnected() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(1, "[INFO] OFFICEBUILD_COSTS {\"status\":\"not_connected\","
				+ "\"message\":\"Not signed in to AWS. Connect to AWS, then try again\"}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).readCosts(null,
				Map.of(), this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("not_connected", outcome.getDetails().get("status"));
	}

	@Test
	public void costsNotRead() throws Exception {
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, new RecordedMaven(), this.passwords);
		assertEquals("not_read", tools.costs().getDetails().get("status"), "No file given");
		Path file = this.folder.resolve("costs.json");
		assertEquals("not_read", tools.costsFile(file).costs().getDetails().get("status"), "Not yet kept");
		Files.writeString(file, "{\"status\":\"not_read\",\"read\":\"2026-12-15T09:00:00Z\"}");
		assertFalse(tools.costs().isSuccess(), "Read, but not offered");
		Files.writeString(file, "half written");
		assertEquals("not_read", tools.costs().getDetails().get("status"), "Unreadable");
	}

	@Test
	public void liveMigrationsWhileReleasing() throws Exception {
		Path file = this.folder.resolve(".release/history.json");
		Files.createDirectories(file.getParent());
		Files.writeString(file, "{\"version\":1,\"status\":\"live\",\"applied\":[{\"version\":\"1\","
				+ "\"script\":\"V1__create_product.sql\",\"checksum\":7},{\"version\":\"2\",\"script\":\"V2__add_price.sql\"}]}");
		RecordedMaven maven = new RecordedMaven();
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords).historyFile(file);
		OfficeBuildTools.Outcome outcome = tools.liveMigrations();
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals(Map.of("status", "live", "source", "live_database", "applied",
				List.of(Map.of("version", "1", "script", "V1__create_product.sql"),
						Map.of("version", "2", "script", "V2__add_price.sql"))),
				outcome.getDetails());
		assertTrue(outcome.getMessage().contains("V1__create_product.sql, V2__add_price.sql. Never change or remove them"),
				outcome.getMessage());
		assertEquals(0, maven.arguments.size(), "AWS never asked");

		// No database, then not read
		Files.writeString(file, "{\"version\":1,\"status\":\"no_database\",\"applied\":[]}");
		assertEquals("no_database", tools.liveMigrations().getDetails().get("status"));
		Files.writeString(file, "{\"version\":1,\"status\":\"not_read\",\"applied\":[]}");
		assertFalse(tools.liveMigrations().isSuccess());
		assertEquals("not_read", tools.liveMigrations().getDetails().get("status"));
		Files.delete(file);
		assertEquals("not_read", tools.liveMigrations().getDetails().get("status"), "Not yet read");
	}

	@Test
	public void liveMigrationsWhilePrototyping() throws Exception {
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, new RecordedMaven(), this.passwords);
		assertEquals(Map.of("status", "no_database", "source", "main", "applied", List.of()),
				tools.liveMigrations().getDetails(), "Not a repository, so nothing live");
		git(this.folder, "init", "--quiet", "--initial-branch=main");
		git(this.folder, "commit", "--quiet", "--allow-empty", "--message", "Start");
		assertEquals("no_database", tools.liveMigrations().getDetails().get("status"), "Nothing live on main");

		// Live, as main keeps it, the change's own branch never read
		Files.writeString(this.folder.resolve("live.json"), "{\"version\":1,\"address\":\"https://shop.example.com\","
				+ "\"applied\":[{\"version\":\"1\",\"script\":\"V1__create_product.sql\",\"checksum\":7}]}\n");
		git(this.folder, "add", "live.json");
		git(this.folder, "commit", "--quiet", "--message", "Live");
		git(this.folder, "switch", "--quiet", "--create", "change/2026-12-18T09-00-00Z");
		Files.writeString(this.folder.resolve("live.json"), "{\"version\":1,\"applied\":[]}\n");
		OfficeBuildTools.Outcome outcome = tools.liveMigrations();
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals(Map.of("status", "live", "source", "main", "applied",
				List.of(Map.of("version", "1", "script", "V1__create_product.sql"))), outcome.getDetails());

		// Live without a database
		git(this.folder, "switch", "--quiet", "main");
		Files.writeString(this.folder.resolve("live.json"), "{\"version\":1,\"address\":\"https://shop.example.com\"}\n");
		git(this.folder, "commit", "--quiet", "--all", "--message", "No database");
		assertEquals("no_database", tools.liveMigrations().getDetails().get("status"));
	}

	private static void git(Path folder, String... arguments) throws Exception {
		List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=Test", "-c", "user.email=test@example.com"));
		command.addAll(List.of(arguments));
		Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes());
		assertEquals(0, process.waitFor(), output);
	}

	@Test
	public void deployedSaysWhatIsStillToDo() throws Exception {
		Path deployed = this.folder.resolve("app/target/officebuild/production/deployed.json");
		Files.createDirectories(deployed.getParent());
		Files.writeString(deployed, "{\"Application\":\"shop\",\"Unanswered\":[\"administrator.password\"]}");
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] BUILD SUCCESS").answer(0, "[INFO] BUILD SUCCESS");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).deploy(null, null,
				Map.of(), null, this.progress::add);
		assertEquals(List.of("administrator.password"), outcome.getDetails().get("unanswered"));
	}

	@Test
	public void addsTheAdministratorWithThePasswordGiven() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] Created user owner, an administrator");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.addUser("owner", "a-long-password", true, null, Map.of("officebuild.emulatorPort", "9397"), this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":user", "-Dofficebuild.emulatorPort=9397"),
				maven.arguments.get(0));
		assertEquals("a-long-password", maven.environments.get(0).get("OFFICECLOUD_USER_PASSWORD"));
		assertEquals("yes", maven.environments.get(0).get("OFFICECLOUD_USER_ADMINISTRATOR"));
		assertFalse(String.join(" ", maven.arguments.get(0)).contains("a-long-password"), "Never on the command line");

		// Checked first
		assertEquals("weak_password", tools.addUser("owner", "short", true, null, Map.of(), this.progress::add).getDetails()
				.get("status"));
		assertEquals("no_username", tools.addUser(" ", "a-long-password", true, null, Map.of(), this.progress::add)
				.getDetails().get("status"));
		assertEquals(1, maven.arguments.size(), "Neither run");
	}

	@Test
	public void pushAnswered() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_PUSH {\"status\":\"pushed\"}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).push(null, Map.of(),
				this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("pushed", outcome.getDetails().get("status"));
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":push"), maven.arguments.get(0));

		// A branch deleted
		outcome = new OfficeBuildTools(this.folder,
				new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_PUSH {\"status\":\"deleted\"}"), this.passwords)
				.push(null, Map.of("officebuild.branch", "release", "officebuild.delete", "true"), this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("deleted", outcome.getDetails().get("status"));
	}

	@Test
	public void pushNotConnected() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(1, "[INFO] OFFICEBUILD_PUSH {\"status\":\"not_connected\","
				+ "\"message\":\"Not signed in to AWS. Connect to AWS, then push again\"}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).push(null, Map.of(),
				this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("not_connected", outcome.getDetails().get("status"));

		// No answer, as Maven failed before it
		outcome = new OfficeBuildTools(this.folder, new RecordedMaven().answer(1, "[ERROR] No plugin"), this.passwords)
				.push(null, Map.of(), this.progress::add);
		assertEquals("failed", outcome.getDetails().get("status"));
	}

	@Test
	public void operationsAnswered() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_OPERATIONS {\"status\":\"current\","
				+ "\"narrow_role\":\"arn:aws:iam::000000000000:role/narrow\",\"run\":\"running\",\"action\":\"Deploy\"}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords)
				.operations("narrow", Map.of("officebuild.commit", "abc"), this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("running", outcome.getDetails().get("run"));
		assertEquals("Deploy", outcome.getDetails().get("action"));
		assertTrue(maven.arguments.get(0).contains(OfficeBuildTools.PLUGIN + ":operations"), maven.arguments.toString());
		assertTrue(maven.arguments.get(0).contains("-Dofficebuild.commit=abc"), maven.arguments.toString());

		// A newer operations stack is never changed
		outcome = new OfficeBuildTools(this.folder, new RecordedMaven().answer(1, "[INFO] OFFICEBUILD_OPERATIONS "
				+ "{\"status\":\"newer\",\"message\":\"shop-operations was made by a newer OfficeBuild\"}"),
				this.passwords).operations(null, Map.of("officebuild.setUp", "true"), this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("newer", outcome.getDetails().get("status"));
	}

	@Test
	public void fetchAnswered() throws Exception {
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, new RecordedMaven().answer(0,
				"[INFO] OFFICEBUILD_FETCH {\"status\":\"not_found\",\"ref\":\"refs/remotes/codecommit/main\"}"),
				this.passwords).fetch(null, Map.of(), this.progress::add);
		assertTrue(outcome.isSuccess(), "Nothing kept yet is not a failure");
		assertEquals("not_found", outcome.getDetails().get("status"));
		outcome = new OfficeBuildTools(this.folder, new RecordedMaven().answer(1,
				"[INFO] OFFICEBUILD_FETCH {\"status\":\"gone\",\"message\":\"There is no repository named shop\"}"),
				this.passwords).fetch(null, Map.of(), this.progress::add);
		assertFalse(outcome.isSuccess());
		assertEquals("gone", outcome.getDetails().get("status"));
	}

	@Test
	public void deployedAnswered() throws Exception {
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, new RecordedMaven().answer(0,
				"[INFO] OFFICEBUILD_DEPLOYED {\"status\":\"deployed\",\"address\":\"https://shop.example.com\","
						+ "\"unanswered\":[\"administrator.password\"]}"),
				this.passwords).deployed(null, Map.of(), this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("https://shop.example.com", outcome.getDetails().get("address"));
		assertEquals(List.of("administrator.password"), outcome.getDetails().get("unanswered"));

		// No answer, as Maven failed before it
		outcome = new OfficeBuildTools(this.folder, new RecordedMaven().answer(1, "[ERROR] No plugin"), this.passwords)
				.deployed(null, Map.of(), this.progress::add);
		assertEquals("failed", outcome.getDetails().get("status"));
	}

	@Test
	public void listComponents() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"listed\","
				+ "\"components\":[{\"name\":\"hosting\",\"used\":\"direct\"}]}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).listComponents();
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("[{\"name\":\"hosting\",\"used\":\"direct\"}]", outcome.getMessage());
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":catalogue"), maven.arguments.get(0));
	}

	@Test
	public void describeComponent() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"described\","
				+ "\"component\":{\"name\":\"key-value-store\",\"guide\":\"# Key value store\\n\","
				+ "\"configuration\":[{\"property\":\"officecloud.dynamodb.table\",\"description\":\"The table\"}],"
				+ "\"services\":[{\"service\":\"Amazon DynamoDB\",\"resources\":[\"AWS::DynamoDB::Table\"]}],"
				+ "\"used\":\"through\",\"through\":\"cognito\"}}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords)
				.describeComponent("key-value-store");
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("# Key value store\n\n## Configuration\n\n* `officecloud.dynamodb.table`: The table\n"
				+ "\n## AWS services\n\n* Amazon DynamoDB: [AWS::DynamoDB::Table]\n"
				+ "\nThe application has it through cognito, but it is not yet added in the code. Add it to use it.",
				outcome.getMessage());
		assertEquals(List.of("-B", "-pl", "app", "-Dofficebuild.name=key-value-store",
				OfficeBuildTools.PLUGIN + ":catalogue"), maven.arguments.get(0));
	}

	@Test
	public void addComponent() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"added\",\"name\":\"storage\",\"pom\":\"app/pom.xml\"}")
				.answer(0, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"already_added\",\"name\":\"storage\",\"pom\":\"app/pom.xml\"}")
				.answer(1, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"not_found\",\"message\":\"No component is named files\"}")
				.answer(1, "[ERROR] Could not resolve net.officefloor.build:platform");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);

		OfficeBuildTools.Outcome added = tools.addComponent("storage");
		assertTrue(added.isSuccess());
		assertEquals("Added storage to app/pom.xml. Now add it to the code as its guide says", added.getMessage());
		assertEquals(List.of("-B", "-pl", "app", "-Dofficebuild.name=storage", OfficeBuildTools.PLUGIN + ":add"),
				maven.arguments.get(0));

		OfficeBuildTools.Outcome again = tools.addComponent("storage");
		assertTrue(again.isSuccess());
		assertEquals("already_added", again.getDetails().get("status"));

		OfficeBuildTools.Outcome unknown = tools.addComponent("files");
		assertFalse(unknown.isSuccess());
		assertEquals("not_found", unknown.getDetails().get("status"));

		OfficeBuildTools.Outcome failed = tools.addComponent("storage");
		assertFalse(failed.isSuccess());
		assertEquals("not_gathered", failed.getDetails().get("status"));
		assertTrue(failed.getMessage().contains("Could not resolve"), failed.getMessage());
	}

	@Test
	public void describeComponentNeeds() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"described\",\"component\":{\"name\":\"google\","
						+ "\"guide\":\"# Google\",\"requires\":[\"cognito\"],\"kind\":\"sign-in\","
						+ "\"needs\":[{\"id\":\"client-file\",\"kind\":\"file\",\"description\":\"Google's client file.\"}],"
						+ "\"used\":\"direct\"}}")
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"needs\",\"name\":\"google\",\"needs\":["
						+ "{\"component\":\"cognito\",\"id\":\"domain\",\"kind\":\"setting\",\"description\":\"The domain.\",\"state\":\"missing\"},"
						+ "{\"component\":\"google\",\"id\":\"client-file\",\"kind\":\"file\",\"description\":\"Google's client file.\",\"state\":\"in_aws\"}]}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords)
				.describeComponent("google");
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertTrue(outcome.getMessage().contains("Adding it adds these first, if not yet added: cognito."),
				outcome.getMessage());
		assertTrue(outcome.getMessage().contains("* `domain` of cognito, a setting: The domain. Still missing.\n"
				+ "* `client-file` of google, a file: Google's client file.\n"), outcome.getMessage());
		assertEquals(List.of("-B", "-pl", "app", "-Dofficebuild.name=google", OfficeBuildTools.PLUGIN + ":needs"),
				maven.arguments.get(1));

		// Not yet used, so only what the description says
		maven = new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"described\",\"component\":{"
				+ "\"name\":\"google\",\"guide\":\"# Google\",\"needs\":[{\"id\":\"client-file\",\"kind\":\"file\","
				+ "\"description\":\"Google's client file.\"}],\"used\":\"no\"}}");
		outcome = new OfficeBuildTools(this.folder, maven, this.passwords).describeComponent("google");
		assertTrue(outcome.getMessage().contains("* `client-file`, a file: Google's client file.\n"), outcome.getMessage());
		assertEquals(1, maven.arguments.size(), "Needs not asked of a component not used");
	}

	@Test
	@SuppressWarnings("unchecked")
	public void addComponentInstalls() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"added\",\"name\":\"google\",\"plugIn\":true,\"pom\":\"app/pom.xml\"}")
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"installed\",\"name\":\"google\","
						+ "\"installed\":[\"cognito\",\"google\"],\"settings\":[\"officecloud/cognito.properties\"],\"needs\":["
						+ "{\"component\":\"cognito\",\"id\":\"domain\",\"kind\":\"setting\",\"description\":\"The domain.\",\"state\":\"missing\"},"
						+ "{\"component\":\"google\",\"id\":\"client-file\",\"kind\":\"file\",\"description\":\"Google's client file.\",\"state\":\"in_aws\"}]}");
		OfficeBuildTools.Outcome added = new OfficeBuildTools(this.folder, maven, this.passwords).addComponent("google");
		assertTrue(added.isSuccess(), added.getMessage());
		assertEquals("added", added.getDetails().get("status"));
		assertEquals(List.of("cognito", "google"), added.getDetails().get("installed"));
		assertEquals(List.of("cognito.domain"), added.getDetails().get("missing"));
		assertTrue(added.getMessage().startsWith("Added google to app/pom.xml, installing cognito, google."),
				added.getMessage());
		assertEquals(List.of("-B", "-pl", "app", "-Dofficebuild.name=google", OfficeBuildTools.PLUGIN + ":install"),
				maven.arguments.get(1));
		assertEquals(2, ((List<Object>) added.getDetails().get("needs")).size());
	}

	@Test
	public void addComponentNotInstalled() throws Exception {
		Path pom = this.folder.resolve("app/pom.xml");
		String before = Files.readString(pom);
		RecordedMaven maven = new RecordedMaven() {
			@Override
			public int run(Path folder, List<String> arguments, Map<String, String> environment,
					java.util.function.Consumer<String> output) {
				if (arguments.contains(OfficeBuildTools.PLUGIN + ":add")) {
					try {
						Files.writeString(pom, before.replace("</project>", "<!-- added --></project>"));
					} catch (java.io.IOException ex) {
						throw new java.io.UncheckedIOException(ex);
					}
				}
				return super.run(folder, arguments, environment, output);
			}
		};
		((RecordedMaven) maven)
				.answer(0, "[INFO] OFFICEBUILD_CATALOGUE {\"status\":\"added\",\"name\":\"google\",\"plugIn\":true,\"pom\":\"app/pom.xml\"}")
				.answer(1, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"failed\",\"name\":\"google\",\"message\":\"The plug in of google failed: no\"}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords)
				.addComponent("google");
		assertFalse(outcome.isSuccess());
		assertEquals("not_installed", outcome.getDetails().get("status"));
		assertEquals(before, Files.readString(pom), "Taken out again");
	}

	@Test
	public void provide() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"saved\",\"name\":\"cognito\",\"need\":\"domain\","
						+ "\"settings\":[\"officecloud/cognito.properties\"]}")
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"not_valid\",\"name\":\"cognito\",\"need\":\"domain\","
						+ "\"pattern\":\"[a-z0-9-]+\"}")
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"not_setting\",\"name\":\"google\",\"need\":\"client-file\"}")
				.answer(1, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"not_added\",\"name\":\"apple\","
						+ "\"message\":\"The application does not use apple. Add it with add_component first\"}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);

		OfficeBuildTools.Outcome saved = tools.provide("cognito", "domain", " my shop ");
		assertTrue(saved.isSuccess(), saved.getMessage());
		assertEquals(List.of("-B", "-pl", "app", "-Dofficebuild.name=cognito", "-Dofficebuild.need=domain",
				"-Dofficebuild.value=my shop", OfficeBuildTools.PLUGIN + ":setting"), maven.arguments.get(0));

		OfficeBuildTools.Outcome notValid = tools.provide("cognito", "domain", "My Shop");
		assertFalse(notValid.isSuccess());
		assertEquals("not_valid", notValid.getDetails().get("status"));
		assertTrue(notValid.getMessage().contains("[a-z0-9-]+"), notValid.getMessage());

		assertEquals("not_setting", tools.provide("google", "client-file", "{}").getDetails().get("status"));
		assertEquals("not_added", tools.provide("apple", "key", "x").getDetails().get("status"));

		// Nothing run without a value
		assertEquals("not_valid", tools.provide("cognito", "domain", " ").getDetails().get("status"));
		assertEquals(4, maven.arguments.size());
	}

	@Test
	public void componentValues() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"values\",\"name\":\"google\",\"values\":["
						+ "{\"id\":\"redirect\",\"description\":\"Authorised redirect URI\",\"value\":\"https://shop.auth.ap-southeast-2.amazoncognito.com/oauth2/idpresponse\"}]}")
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"values\",\"name\":\"google\",\"values\":[]}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome values = tools.componentValues("google");
		assertTrue(values.isSuccess(), values.getMessage());
		assertTrue(values.getMessage().contains(
				"* `redirect`, Authorised redirect URI: https://shop.auth.ap-southeast-2.amazoncognito.com/oauth2/idpresponse"),
				values.getMessage());
		assertEquals(List.of("-B", "-pl", "app", "-Dofficebuild.name=google", "-Dofficebuild.region=ap-southeast-2",
				OfficeBuildTools.PLUGIN + ":values"), maven.arguments.get(0));

		// Once live, its address
		Path deployed = Project.find(this.folder).getDeployedFile("production");
		Files.createDirectories(deployed.getParent());
		Files.writeString(deployed, "{\"address\":\"https://shop.example.com\"}");
		tools.componentValues("google");
		assertEquals(List.of("-B", "-pl", "app", "-Dofficebuild.name=google", "-Dofficebuild.region=ap-southeast-2",
				"-Dofficebuild.address=https://shop.example.com", OfficeBuildTools.PLUGIN + ":values"),
				maven.arguments.get(1));
	}

	@Test
	public void removeComponent() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"removed\",\"name\":\"google\",\"removed\":[\"google\",\"cognito\"]}")
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"required_by\",\"name\":\"cognito\",\"by\":[\"password\"]}")
				.answer(1, "[ERROR] No plugin");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome removed = tools.removeComponent("google");
		assertTrue(removed.isSuccess(), removed.getMessage());
		assertTrue(removed.getMessage().startsWith("Removed google, cognito."), removed.getMessage());
		assertEquals(List.of("-B", "-pl", "app", "-Dofficebuild.name=google", OfficeBuildTools.PLUGIN + ":remove"),
				maven.arguments.get(0));

		OfficeBuildTools.Outcome required = tools.removeComponent("cognito");
		assertFalse(required.isSuccess());
		assertEquals("required_by", required.getDetails().get("status"));
		assertTrue(required.getMessage().contains("password"), required.getMessage());

		assertEquals("failed", tools.removeComponent("google").getDetails().get("status"));
	}

	@Test
	public void secrets() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"secrets\","
				+ "\"needs\":[{\"component\":\"google\",\"id\":\"client-secret\",\"state\":\"missing\"}],"
				+ "\"others\":[],\"missing\":1}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).secrets("person",
				Map.of(), this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals(1, outcome.getDetails().get("missing"));
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":secrets", "-Dofficebuild.profile=person"),
				maven.arguments.get(0));
	}

	@Test
	public void signInWays() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"ways\","
				+ "\"ways\":[{\"id\":\"google\",\"label\":\"Google\","
				+ "\"signInAddress\":\"https://shop.example.com/api/auth/login/google\",\"fields\":[]}]}");
		OfficeBuildTools.Outcome outcome = new OfficeBuildTools(this.folder, maven, this.passwords).signInWays(null,
				Map.of(), this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals(1, ((List<?>) outcome.getDetails().get("ways")).size());
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":sign-in-ways"), maven.arguments.get(0));
	}

	@Test
	public void addAdministrator() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"added\",\"way\":\"password\"}")
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"not_signed_in\",\"way\":\"google\","
						+ "\"message\":\"No one is signed in to shop in the web window. Sign in there, then try again\"}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);

		// What is typed only in Maven's environment, never on its command line
		OfficeBuildTools.Outcome added = tools.addAdministrator("password",
				Map.of("user.username", "keeper", "user.password", "typed-password"), null, null, Map.of(),
				this.progress::add);
		assertTrue(added.isSuccess(), added.getMessage());
		assertTrue(maven.environments.get(0).get("OFFICEBUILD_ADMINISTRATOR_ANSWERS").contains("typed-password"));
		assertTrue(maven.arguments.get(0).stream().noneMatch((argument) -> argument.contains("typed-password")));
		assertTrue(maven.arguments.get(0).contains("-Dofficebuild.way=password"), maven.arguments.get(0).toString());
		assertFalse(maven.environments.get(0).containsKey("OFFICEBUILD_COOKIES"));

		// The web window's cookies too
		OfficeBuildTools.Outcome notSignedIn = tools.addAdministrator("google", Map.of(), "session=live-token", null,
				Map.of(), this.progress::add);
		assertFalse(notSignedIn.isSuccess());
		assertEquals("not_signed_in", notSignedIn.getDetails().get("status"));
		assertEquals("session=live-token", maven.environments.get(1).get("OFFICEBUILD_COOKIES"));
		assertTrue(maven.arguments.get(1).stream().noneMatch((argument) -> argument.contains("live-token")));
	}

	@Test
	public void provideSecret() throws Exception {
		RecordedMaven maven = new RecordedMaven()
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"saved\",\"name\":\"google\","
						+ "\"need\":\"client-secret\",\"secrets\":[\"cognito.provider.google.client_secret\"]}")
				.answer(0, "[INFO] OFFICEBUILD_COMPONENT {\"status\":\"not_valid\",\"name\":\"apple\","
						+ "\"need\":\"key\",\"message\":\"That is not the key file\"}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);

		// A secret only in Maven's environment, never on its command line
		OfficeBuildTools.Outcome saved = tools.provideSecret("google", "client-secret", "typed-secret", null, null,
				Map.of(), this.progress::add);
		assertTrue(saved.isSuccess(), saved.getMessage());
		assertEquals("typed-secret", maven.environments.get(0).get("OFFICEBUILD_SECRET"));
		assertTrue(maven.arguments.get(0).stream().noneMatch((argument) -> argument.contains("typed-secret")));
		assertTrue(maven.arguments.get(0).containsAll(List.of(OfficeBuildTools.PLUGIN + ":provide-secret",
				"-Dofficebuild.name=google", "-Dofficebuild.need=client-secret")), maven.arguments.get(0).toString());
		assertFalse(saved.getMessage().contains("typed-secret"));

		// A file by its path
		Path file = this.folder.resolve("AuthKey.p8");
		OfficeBuildTools.Outcome notValid = tools.provideSecret("apple", "key", null, file, null, Map.of(),
				this.progress::add);
		assertFalse(notValid.isSuccess());
		assertEquals("That is not the key file", notValid.getMessage());
		assertTrue(maven.arguments.get(1).contains("-Dofficebuild.file=" + file.toAbsolutePath()));
		assertFalse(maven.environments.get(1).containsKey("OFFICEBUILD_SECRET"));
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
		assertEquals(Map.of("application", "shop", "region", "ap-southeast-2", "address", "https://d1.cloudfront.net",
				"unanswered", List.of()), outcome.getDetails());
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
	public void builds() throws Exception {
		RecordedMaven maven = new RecordedMaven();
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		assertEquals("Built shop, with its tests passing", tools.build(true, Map.of(), this.progress::add).getMessage());
		assertEquals(List.of("-B", "install"), maven.arguments.get(0));
	}

	@Test
	public void destroyOnlyAsPressed() throws Exception {
		RecordedMaven maven = new RecordedMaven().answer(0,
				"[INFO] OFFICEBUILD_DESTROY {\"status\":\"confirm_needed\",\"found\":[{\"kind\":\"stack\",\"name\":\"shop\"}]}");
		OfficeBuildTools tools = new OfficeBuildTools(this.folder, maven, this.passwords);
		OfficeBuildTools.Outcome outcome = tools.destroy("check", Map.of("officebuild.region", "ap-southeast-2"),
				this.progress::add);
		assertTrue(outcome.isSuccess(), outcome.getMessage());
		assertEquals("confirm_needed", outcome.getDetails().get("status"));
		assertEquals(List.of("-B", "-pl", "app", OfficeBuildTools.PLUGIN + ":destroy", "-Dofficebuild.profile=check",
				"-Dofficebuild.region=ap-southeast-2"), maven.arguments.get(0));
	}

}
