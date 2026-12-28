package net.officefloor.build.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <p>
 * How far the application's tests have got as they run, written into a folder
 * another program reads, such as OfficeAssistant showing them as they run.
 * <p>
 * <code>tests.json</code> holds the run and the Java tests, counted from what
 * Maven's Surefire says of each test class, as their total is not known until
 * they end. <code>blackbox.json</code> holds the black box tests, all counted
 * together, of a total Playwright knows from the start, written by a reporter
 * named in <code>PW_TEST_REPORTER</code>. It reaches Playwright through Maven,
 * the test running it and pnpm, so a project needs nothing of its own for it.
 *
 * @author Daniel Sagenschneider
 */
public class TestProgress {

	/**
	 * File holding the run and its Java tests.
	 */
	public static final String TESTS_FILE = "tests.json";

	/**
	 * File holding the black box tests.
	 */
	public static final String BLACK_BOX_FILE = "blackbox.json";

	/**
	 * Environment variable Playwright reads, adding the reporter it names.
	 */
	static final String REPORTER = "PW_TEST_REPORTER";

	/**
	 * Environment variable naming the file the reporter writes.
	 */
	static final String BLACK_BOX_PROGRESS = "OFFICEBUILD_BLACK_BOX_PROGRESS";

	/**
	 * Environment variable naming the run, so the black box tests are known to
	 * be of it.
	 */
	static final String TEST_RUN = "OFFICEBUILD_TEST_RUN";

	/**
	 * Environment variable having the reporter stop the black box tests once one
	 * fails.
	 */
	static final String STOP_AT_FAILURE = "OFFICEBUILD_STOP_AT_FAILURE";

	/**
	 * Run of the tests of the change.
	 */
	public static final String CHANGE = "change";

	/**
	 * Run of the tests against the code from before the change. One failing
	 * already shows they notice the change, so the black box tests stop there,
	 * as each of the rest may wait its whole time for what is not there yet.
	 */
	public static final String BEFORE = "before";

	/**
	 * Surefire's line for each test class, such as
	 * <code>Tests run: 3, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 1.2 s &lt;&lt;&lt; FAILURE! -- in app.ShopTest</code>.
	 */
	private static final Pattern CLASS_RESULT = Pattern
			.compile("Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+), Time elapsed: .* in (\\S+)\\s*$");

	/**
	 * Test class running the black box tests, which are counted by their own
	 * reporter, not as one Java test.
	 */
	private static final String BLACK_BOX_CLASS = "BlackBoxTest";

	/**
	 * Numbers each run.
	 */
	private static final AtomicLong RUNS = new AtomicLong(System.currentTimeMillis());

	/**
	 * Folder written into.
	 */
	private final Path folder;

	/**
	 * Playwright reporter, written into the folder.
	 */
	private final Path reporter;

	/**
	 * Instantiate, writing the reporter into the folder.
	 *
	 * @param folder Folder to write into.
	 * @throws IOException If fails to write the reporter.
	 */
	public TestProgress(Path folder) throws IOException {
		this.folder = folder.toAbsolutePath();
		Files.createDirectories(this.folder);
		this.reporter = this.folder.resolve("test-progress-reporter.cjs");
		try (InputStream source = TestProgress.class.getResourceAsStream("test-progress-reporter.cjs")) {
			if (source == null) {
				throw new IOException("The test progress reporter is missing");
			}
			Files.copy(source, this.reporter, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/**
	 * Begins a run of the tests.
	 *
	 * @param kind {@link #CHANGE} or {@link #BEFORE}.
	 * @return {@link Run}.
	 */
	public Run begin(String kind) {
		Run run = new Run(String.valueOf(RUNS.incrementAndGet()), kind);
		try {
			Files.deleteIfExists(this.folder.resolve(BLACK_BOX_FILE));
		} catch (IOException ex) {
			// Known by its run, so an old one is not shown
		}
		run.write("running");
		return run;
	}

	/**
	 * A run of the tests.
	 */
	public class Run {

		private final String id;

		private final String kind;

		private int passed = 0;

		private int failed = 0;

		private Run(String id, String kind) {
			this.id = id;
			this.kind = kind;
		}

		/**
		 * Obtains the environment the tests run with, so the black box tests
		 * report.
		 *
		 * @return Environment.
		 */
		public Map<String, String> environment() {
			return Map.of(REPORTER, TestProgress.this.reporter.toString(), BLACK_BOX_PROGRESS,
					TestProgress.this.folder.resolve(BLACK_BOX_FILE).toString(), TEST_RUN, this.id, STOP_AT_FAILURE,
					String.valueOf(BEFORE.equals(this.kind)));
		}

		/**
		 * Reads a line Maven wrote, counting the Java tests of each class run.
		 *
		 * @param line Line.
		 */
		public synchronized void line(String line) {
			Matcher matcher = CLASS_RESULT.matcher(line);
			if (!matcher.find() || matcher.group(5).endsWith(BLACK_BOX_CLASS)) {
				return;
			}
			int run = Integer.parseInt(matcher.group(1));
			int failures = Integer.parseInt(matcher.group(2)) + Integer.parseInt(matcher.group(3));
			int skipped = Integer.parseInt(matcher.group(4));
			this.failed += failures;
			this.passed += Math.max(0, run - failures - skipped);
			this.write("running");
		}

		/**
		 * Ends the run.
		 *
		 * @param isPassed Whether everything built and every test passed.
		 */
		public synchronized void end(boolean isPassed) {
			this.write(isPassed ? "passed" : "failed");
		}

		private synchronized void write(String state) {
			String json = "{\"run\":\"" + this.id + "\",\"kind\":\"" + this.kind + "\",\"state\":\"" + state
					+ "\",\"java\":{\"passed\":" + this.passed + ",\"failed\":" + this.failed + "}}";
			Path file = TestProgress.this.folder.resolve(TESTS_FILE);
			try {
				// Written whole, then moved in place, so it is never read half written
				Path writing = Files.createTempFile(TestProgress.this.folder, "tests-", ".json");
				Files.writeString(writing, json, StandardCharsets.UTF_8);
				Files.move(writing, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException ex) {
				// Progress is only shown, so the tests carry on without it
			}
		}
	}

}
