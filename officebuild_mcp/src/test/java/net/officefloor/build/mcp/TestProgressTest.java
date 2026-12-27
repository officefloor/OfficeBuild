package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link TestProgress}.
 *
 * @author Daniel Sagenschneider
 */
public class TestProgressTest {

	@TempDir
	Path folder;

	@Test
	public void countsTheJavaTestsAsEachClassRuns() throws Exception {
		TestProgress progress = new TestProgress(this.folder);
		assertTrue(Files.isRegularFile(this.folder.resolve("test-progress-reporter.cjs")), "Reporter written");
		Files.writeString(this.folder.resolve(TestProgress.BLACK_BOX_FILE), "{\"run\":\"old\"}");

		TestProgress.Run run = progress.begin(TestProgress.CHANGE);
		assertFalse(Files.exists(this.folder.resolve(TestProgress.BLACK_BOX_FILE)), "Earlier black box tests removed");
		String id = run.environment().get(TestProgress.TEST_RUN);
		assertEquals("{\"run\":\"" + id + "\",\"kind\":\"change\",\"state\":\"running\",\"java\":{\"passed\":0,\"failed\":0}}",
				this.tests());

		run.line("[INFO] Running app.ShopTest");
		run.line("[INFO] Tests run: 4, Failures: 0, Errors: 0, Skipped: 1, Time elapsed: 1.2 s -- in app.ShopTest");
		run.line("[ERROR] Tests run: 3, Failures: 1, Errors: 1, Skipped: 0, Time elapsed: 0.4 s <<< FAILURE! -- in app.CartTest");
		// The black box tests are counted by their own reporter
		run.line("[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 90 s -- in app.BlackBoxTest");
		// Maven's summary is not a class
		run.line("[ERROR] Tests run: 8, Failures: 1, Errors: 1, Skipped: 1");
		run.end(false);
		assertEquals("{\"run\":\"" + id + "\",\"kind\":\"change\",\"state\":\"failed\",\"java\":{\"passed\":4,\"failed\":2}}",
				this.tests());
	}

	@Test
	public void namesTheReporterForTheBlackBoxTests() throws Exception {
		TestProgress.Run run = new TestProgress(this.folder).begin(TestProgress.BEFORE);
		Map<String, String> environment = run.environment();
		assertEquals(this.folder.resolve("test-progress-reporter.cjs").toAbsolutePath().toString(),
				environment.get("PW_TEST_REPORTER"));
		assertEquals(this.folder.resolve(TestProgress.BLACK_BOX_FILE).toAbsolutePath().toString(),
				environment.get("OFFICEBUILD_BLACK_BOX_PROGRESS"));
		assertTrue(this.tests().contains("\"kind\":\"before\""));

		// One failing on the code from before the change is enough, while every test of the change is run
		assertEquals("true", environment.get("OFFICEBUILD_STOP_AT_FAILURE"));
		assertEquals("false",
				new TestProgress(this.folder).begin(TestProgress.CHANGE).environment().get("OFFICEBUILD_STOP_AT_FAILURE"));
	}

	private String tests() throws Exception {
		return Files.readString(this.folder.resolve(TestProgress.TESTS_FILE));
	}

}
