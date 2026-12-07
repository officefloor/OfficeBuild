package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import net.officefloor.build.quality.Finding;
import net.officefloor.build.quality.SecretScan;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Runs the security tools that are not AI over the application: for now,
 * looking for secrets left in its files. The static security rules are part of
 * <code>officebuild:quality</code>, so any breach of them already fails.
 * <p>
 * Each finding has a severity, <code>critical</code>, <code>high</code>,
 * <code>medium</code> or <code>low</code>, and never holds the secret itself.
 * Which severities must be fixed is decided by what runs it, so it never fails
 * the build. The answer is written as one line, <code>OFFICEBUILD_SECURITY</code>
 * followed by its JSON: <code>scanned</code> with its <code>findings</code>, or
 * <code>not_scanned</code> with its <code>message</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "security", aggregator = true, threadSafe = true)
public class SecurityMojo extends AbstractMojo {

	/**
	 * Start of the answer's line.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_SECURITY ";

	/**
	 * Folder the build was started in.
	 */
	@Parameter(defaultValue = "${session.executionRootDirectory}", readonly = true)
	File root;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Path from = this.root.toPath().toAbsolutePath().normalize();
		Map<String, Object> answer = new LinkedHashMap<>();
		try {
			List<Finding> findings = SecretScan.scan(from);
			List<Map<String, Object>> given = new ArrayList<>();
			for (Finding finding : findings) {
				getLog().warn(finding.toString());
				Map<String, Object> each = new LinkedHashMap<>();
				each.put("source", finding.source());
				each.put("rule", finding.rule());
				each.put("file", finding.file());
				each.put("line", finding.line());
				each.put("severity", finding.severity());
				each.put("message", finding.message());
				given.add(each);
			}
			getLog().info(findings.isEmpty() ? "The security tools found nothing"
					: "The security tools found " + findings.size() + " issues");
			answer.put("status", "scanned");
			answer.put("findings", given);
		} catch (Exception ex) {
			answer.clear();
			answer.put("status", "not_scanned");
			answer.put("message", "The security tools could not run: " + ex.getMessage());
		}
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
	}

}
