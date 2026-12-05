package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import net.officefloor.build.run.LocalRun;
import net.officefloor.cloud.awsemulator.AwsEmulator;
import net.officefloor.build.run.UsageQuery;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Asks what was done in the application running locally, with a Logs Insights
 * query of its log group in AWS Emulator, as <code>officebuild:run</code>
 * started it.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_USAGE</code> followed by
 * its JSON: <code>answered</code> with its <code>rows</code>, or a failure,
 * <code>not_running</code> or <code>query_failed</code>, with its
 * <code>message</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "usage", threadSafe = true)
public class UsageMojo extends AbstractMojo {

	/**
	 * Start of the answer's line.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_USAGE ";

	/**
	 * Logs Insights query, such as
	 * <code>filter ispresent(usage) | stats count(*) by usage, prompt</code>.
	 */
	@Parameter(property = "officebuild.query", required = true)
	String query;

	/**
	 * How many days back to look. The lines are kept 30 days.
	 */
	@Parameter(property = "officebuild.days", defaultValue = "30")
	int days;

	/**
	 * Directory of the project.
	 */
	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Path running = this.baseDirectory.toPath().resolve("target").resolve("officebuild").resolve("run")
				.resolve(LocalRun.RUN_FILE);
		if (!Files.isRegularFile(running)) {
			this.fail("not_running", "The application is not running. Run it first");
		}
		JsonNode run;
		AwsEmulator emulator;
		try {
			run = mapper.readTree(Files.readString(running));
			emulator = AwsEmulator.connect(run.path("emulatorPort").asInt(LocalRun.RUN_EMULATOR_PORT),
					Duration.ofSeconds(5));
		} catch (Exception ex) {
			this.fail("not_running", "The application is not running. Run it first");
			return;
		}
		String logGroup = run.path("logGroup").asString(null);
		if (logGroup == null) {
			this.fail("query_failed", "The application has no log group");
		}
		try (CloudWatchLogsClient logs = emulator.configure(CloudWatchLogsClient.builder()).build()) {
			List<Map<String, String>> rows = UsageQuery.run(logs, logGroup, this.query, Duration.ofDays(this.days),
					Clock.systemUTC());
			Map<String, Object> answer = new LinkedHashMap<>();
			answer.put("status", "answered");
			answer.put("rows", rows);
			getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		} catch (Exception ex) {
			this.fail("query_failed", "The query failed: " + ex.getMessage());
		}
	}

	/**
	 * Writes the failure's line, then fails.
	 */
	private void fail(String status, String message) throws MojoFailureException {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", status);
		answer.put("message", message);
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		throw new MojoFailureException(message);
	}

}
