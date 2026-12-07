package net.officefloor.build.quality;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * <p>
 * Looks for secrets left in an application's files.
 * <p>
 * Each finding names the file, the line and the kind of secret, never the
 * secret itself, so a finding is safe to show. The seed data, in
 * <code>seed</code>, and the tests' copy of it, in <code>tests/data</code>, are
 * only for trying the application on the person's computer, never deployed, so
 * their passwords are left out.
 *
 * @author Daniel Sagenschneider
 */
public class SecretScan {

	/**
	 * Where the findings are from.
	 */
	public static final String SOURCE = "secrets";

	/**
	 * Largest file looked in.
	 */
	private static final long MOST_BYTES = 1024 * 1024;

	/**
	 * A kind of secret.
	 */
	private record Kind(String rule, Pattern pattern, String severity, String message) {
	}

	/**
	 * The kinds of secret. Those whose form is certain are critical. A value
	 * merely named like a secret is medium, as it may well be none.
	 */
	private static final List<Kind> KINDS = List.of(
			new Kind("private_key",
					Pattern.compile("-----BEGIN (?:RSA |EC |DSA |OPENSSH |ENCRYPTED |PGP )?PRIVATE KEY(?: BLOCK)?-----"),
					Severity.CRITICAL, "A private key is in the code"),
			new Kind("aws_access_key", Pattern.compile("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"), Severity.CRITICAL,
					"An AWS access key is in the code"),
			new Kind("aws_secret_key",
					Pattern.compile("(?i)aws.{0,20}(?:secret|private).{0,20}['\"][0-9a-zA-Z/+]{40}['\"]"),
					Severity.CRITICAL, "An AWS secret key is in the code"),
			new Kind("github_token", Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{36,}\\b"), Severity.CRITICAL,
					"A GitHub token is in the code"),
			new Kind("stripe_key", Pattern.compile("\\b(?:sk|rk)_live_[0-9A-Za-z]{20,}\\b"), Severity.CRITICAL,
					"A Stripe live key is in the code"),
			new Kind("slack_token", Pattern.compile("\\bxox[abposr]-[0-9A-Za-z-]{10,}\\b"), Severity.CRITICAL,
					"A Slack token is in the code"),
			new Kind("anthropic_key", Pattern.compile("\\bsk-ant-[A-Za-z0-9_-]{20,}"), Severity.CRITICAL,
					"An Anthropic key is in the code"),
			new Kind("google_api_key", Pattern.compile("\\bAIza[0-9A-Za-z_-]{35}\\b"), Severity.HIGH,
					"A Google API key is in the code"),
			new Kind("named_secret", Pattern.compile(
					"(?i)(?:password|passwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token)[\"']?\\s*[:=]\\s*[\"'][^\"'\\s]{8,}[\"']"),
					Severity.MEDIUM, "A value named like a secret is in the code. Keep secrets with OfficeCloud"));

	/**
	 * Files never looked in, as they are not the application's own, or are
	 * allowed to hold what looks like a secret.
	 */
	private static final List<String> LEFT_OUT = List.of("seed/", "tests/data/", "node_modules/", "target/", "dist/");

	/**
	 * Lock files, holding only what packages are installed.
	 */
	private static final List<String> LOCK_FILES = List.of("pnpm-lock.yaml", "package-lock.json", "yarn.lock");

	/**
	 * Looks for secrets in the application's files that Git keeps or would
	 * keep: committed, changed, or added and not ignored.
	 *
	 * @param root Application's folder, a Git repository.
	 * @return Findings.
	 * @throws IOException If fails to list or read the files.
	 */
	public static List<Finding> scan(Path root) throws IOException {
		List<Finding> findings = new ArrayList<>();
		for (String file : files(root)) {
			if (LEFT_OUT.stream().anyMatch((folder) -> file.startsWith(folder) || file.contains("/" + folder))
					|| LOCK_FILES.stream().anyMatch((lock) -> file.equals(lock) || file.endsWith("/" + lock))) {
				continue;
			}
			Path path = root.resolve(file);
			if (!Files.isRegularFile(path) || (Files.size(path) > MOST_BYTES)) {
				continue;
			}
			byte[] content = Files.readAllBytes(path);
			if (isBinary(content)) {
				continue;
			}
			List<String> lines = new String(content, StandardCharsets.UTF_8).lines().toList();
			for (int index = 0; index < lines.size(); index++) {
				for (Kind kind : KINDS) {
					if (kind.pattern().matcher(lines.get(index)).find()) {
						findings.add(new Finding(SOURCE, kind.rule(), file, index + 1, kind.severity(), kind.message()));
						break;
					}
				}
			}
		}
		return findings;
	}

	private static boolean isBinary(byte[] content) {
		for (int index = 0; index < Math.min(content.length, 8000); index++) {
			if (content[index] == 0) {
				return true;
			}
		}
		return false;
	}

	private static List<String> files(Path root) throws IOException {
		Process process = new ProcessBuilder("git", "-c", "core.quotepath=off", "ls-files", "--cached", "--others",
				"--exclude-standard").directory(root.toFile()).redirectErrorStream(true).start();
		List<String> lines = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines()
				.toList();
		try {
			if (process.waitFor() != 0) {
				throw new IOException("git ls-files failed: " + String.join("\n", lines));
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted listing the files", ex);
		}
		return lines.stream().distinct().sorted().toList();
	}

}
