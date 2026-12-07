package net.officefloor.build.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link SecretScan}. The secrets are put together as the tests run, so
 * this file holds none for the scan to find.
 *
 * @author Daniel Sagenschneider
 */
public class SecretScanTest {

	@TempDir
	Path folder;

	@BeforeEach
	public void repository() throws Exception {
		this.git("init", "--quiet");
	}

	@Test
	public void findsEachKindOfSecret() throws Exception {
		this.write("app/src/main/java/app/Keys.java", String.join("\n", "class Keys {",
				"\tString aws = \"AKIA" + "ABCDEFGHIJKLMNOP\";", //
				"\tString github = \"ghp_" + "a".repeat(36) + "\";", //
				"\tString stripe = \"sk_live_" + "b".repeat(24) + "\";", //
				"\tString ai = \"sk-ant-" + "c".repeat(30) + "\";", //
				"\tString password = \"" + "hunter2hunter2" + "\";", //
				"\tString fine = \"hello\";", //
				"}"));
		this.write("deploy/key.pem", "-----BEGIN " + "RSA PRIVATE KEY-----\nabc\n");
		List<Finding> findings = SecretScan.scan(this.folder);
		assertEquals(List.of("app/src/main/java/app/Keys.java:2 aws_access_key critical",
				"app/src/main/java/app/Keys.java:3 github_token critical",
				"app/src/main/java/app/Keys.java:4 stripe_key critical",
				"app/src/main/java/app/Keys.java:5 anthropic_key critical",
				"app/src/main/java/app/Keys.java:6 named_secret medium", "deploy/key.pem:1 private_key critical"),
				findings.stream().map((finding) -> finding.file() + ":" + finding.line() + " " + finding.rule() + " "
						+ finding.severity()).toList());
		for (Finding finding : findings) {
			assertFalse(finding.toString().contains("ABCDEFGHIJKLMNOP") || finding.toString().contains("hunter2"),
					"Secret never shown: " + finding);
		}
	}

	@Test
	public void leavesOutWhatMayHoldThem() throws Exception {
		String password = "\"password\": \"try-it-" + "locally\"";
		this.write("seed/users/customers.json", "{ \"alice\": { " + password + " } }");
		this.write("seed/README.md", "Such as { " + password + " }");
		this.write("tests/data/users/customers.json", "{ \"alice\": { " + password + " } }");
		this.write("web/node_modules/pkg/index.js", "const key = \"AKIA" + "ABCDEFGHIJKLMNOP\";");
		this.write("web/pnpm-lock.yaml", "key: AKIA" + "ABCDEFGHIJKLMNOP");
		this.write(".gitignore", "ignored.txt\n");
		this.write("ignored.txt", "AKIA" + "ABCDEFGHIJKLMNOP");
		Files.write(this.folder.resolve("image.png"), new byte[] { 0, 'A', 'K', 'I', 'A' });
		assertEquals(List.of(), SecretScan.scan(this.folder));
	}

	@Test
	public void severities() {
		assertTrue(Severity.isAtLeast(Severity.CRITICAL, Severity.HIGH));
		assertTrue(Severity.isAtLeast(Severity.HIGH, Severity.HIGH));
		assertFalse(Severity.isAtLeast(Severity.MEDIUM, Severity.HIGH));
		assertFalse(Severity.isAtLeast("unknown", Severity.LOW));
	}

	private void write(String file, String content) throws Exception {
		Path path = this.folder.resolve(file);
		Files.createDirectories(path.getParent());
		Files.writeString(path, content);
	}

	private void git(String... arguments) throws Exception {
		List<String> command = new ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		assertEquals(0, new ProcessBuilder(command).directory(this.folder.toFile()).inheritIO().start().waitFor());
	}

}
