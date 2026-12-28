package net.officefloor.build.deployer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;

/**
 * <p>
 * Pushes, fetches and deletes a branch of the application's CodeCommit
 * repository with Git, signing
 * in as AWS's <code>git-remote-codecommit</code> does, so no AWS command line
 * is needed and nothing long lived is kept.
 * <p>
 * The user name is the access key, with the session token after a
 * <code>%</code>. The password is the time, then <code>Z</code>, then a
 * Signature Version 4 signature of <code>GIT</code> on the repository's path,
 * for the service <code>codecommit</code>. They reach Git through its
 * environment, never its command line, so they are not seen in the list of
 * processes, and are never written down.
 *
 * @author Daniel Sagenschneider
 */
public class CodePush {

	/**
	 * Status of a push or fetch.
	 */
	public enum Status {

		/**
		 * Pushed, or already there.
		 */
		PUSHED,

		/**
		 * Refused, as the repository has changes not in the branch, or its branch
		 * is not as expected.
		 */
		REJECTED,

		/**
		 * Fetched.
		 */
		FETCHED,

		/**
		 * The repository has no such branch, so nothing was fetched.
		 */
		NOT_FOUND,

		/**
		 * Deleted, or not there to delete.
		 */
		DELETED,

		/**
		 * CodeCommit answered there is no repository of the application's name:
		 * never made, or deleted. Never answered when CodeCommit refuses, so a
		 * fault of access is never taken as the code being gone.
		 */
		GONE,

		/**
		 * Failed for another reason.
		 */
		FAILED
	}

	/**
	 * Outcome of a push.
	 *
	 * @param status {@link Status}.
	 * @param output What Git said, kept for the message to the person's AI.
	 */
	public record Result(Status status, String output) {
	}

	/**
	 * Environment variable giving the user name to Git's credential helper.
	 */
	static final String USERNAME_VARIABLE = "OFFICEBUILD_GIT_USERNAME";

	/**
	 * Environment variable giving the password to Git's credential helper.
	 */
	static final String PASSWORD_VARIABLE = "OFFICEBUILD_GIT_PASSWORD";

	/**
	 * Git's credential helper, answering from the environment, so nothing is
	 * kept.
	 */
	static final String CREDENTIAL_HELPER = "!f() { test \"$1\" = get && echo username=\"$" + USERNAME_VARIABLE
			+ "\" && echo password=\"$" + PASSWORD_VARIABLE + "\"; }; f";

	private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
			.withZone(ZoneOffset.UTC);

	/**
	 * Obtains the user name for Git.
	 *
	 * @param credentials {@link AwsCredentials}.
	 * @return User name.
	 */
	static String username(AwsCredentials credentials) {
		String token = (credentials instanceof AwsSessionCredentials session) ? "%" + session.sessionToken() : "";
		return credentials.accessKeyId() + token;
	}

	/**
	 * Obtains the password for Git, signed for the moment given.
	 *
	 * @param repository  Address of the repository.
	 * @param region      {@link Region} of the repository.
	 * @param credentials {@link AwsCredentials}.
	 * @param now         Time of signing.
	 * @return Password.
	 */
	static String password(URI repository, Region region, AwsCredentials credentials, Instant now) {
		try {
			String timestamp = TIMESTAMP.format(now);
			String date = timestamp.substring(0, 8);
			String canonical = "GIT\n" + repository.getRawPath() + "\n\nhost:" + host(repository) + "\n\nhost\n";
			String scope = date + "/" + region.id() + "/codecommit/aws4_request";
			String toSign = "AWS4-HMAC-SHA256\n" + timestamp + "\n" + scope + "\n" + HexFormat.of().formatHex(
					MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
			byte[] key = hmac(("AWS4" + credentials.secretAccessKey()).getBytes(StandardCharsets.UTF_8), date);
			key = hmac(key, region.id());
			key = hmac(key, "codecommit");
			key = hmac(key, "aws4_request");
			return timestamp + "Z" + HexFormat.of().formatHex(hmac(key, toSign));
		} catch (GeneralSecurityException ex) {
			throw new IllegalStateException("Unable to sign for CodeCommit", ex);
		}
	}

	/**
	 * Obtains the host signed, with its port only if not the usual one, as Git
	 * sends it.
	 */
	private static String host(URI repository) {
		return (repository.getPort() == -1) ? repository.getHost() : repository.getHost() + ":" + repository.getPort();
	}

	private static byte[] hmac(byte[] key, String value) throws GeneralSecurityException {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(key, "HmacSHA256"));
		return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * Pushes a branch.
	 *
	 * @param folder      Folder of the Git repository.
	 * @param branch      Branch to push, to the same branch in the repository.
	 * @param repository  Address of the repository.
	 * @param region      {@link Region} of the repository.
	 * @param credentials {@link AwsCredentials}.
	 * @param certificate Certificate to trust, such as AWS Emulator's, or
	 *                    <code>null</code> for the system's.
	 * @return {@link Result}.
	 * @throws IOException If Git can not be run.
	 */
	public static Result push(Path folder, String branch, URI repository, Region region, AwsCredentials credentials,
			Path certificate) throws IOException {
		return push(folder, branch, false, repository, region, credentials, certificate);
	}

	/**
	 * Pushes a branch, replacing it in the repository when forced, as for a
	 * prototype's branch that only this computer works on, which going back
	 * rewrites.
	 *
	 * @param folder      Folder of the Git repository.
	 * @param branch      Branch to push, to the same branch in the repository.
	 * @param isForced    Whether to replace the branch, even losing what the
	 *                    repository has of it that this has not.
	 * @param repository  Address of the repository.
	 * @param region      {@link Region} of the repository.
	 * @param credentials {@link AwsCredentials}.
	 * @param certificate Certificate to trust, such as AWS Emulator's, or
	 *                    <code>null</code> for the system's.
	 * @return {@link Result}.
	 * @throws IOException If Git can not be run.
	 */
	public static Result push(Path folder, String branch, boolean isForced, URI repository, Region region,
			AwsCredentials credentials, Path certificate) throws IOException {
		Ran ran = git(folder, repository, region, credentials, certificate, "push", "--porcelain",
				repository.toString(), (isForced ? "+" : "") + "refs/heads/" + branch + ":refs/heads/" + branch);
		// With --porcelain, a refused branch is a line starting with !
		return pushed(ran, branch, Status.PUSHED);
	}

	/**
	 * Pushes a branch only if the repository's is still as last seen, so two
	 * computers never replace each other's without knowing, as for the release
	 * branch, which is the lock. Git checks it under the repository's own lock,
	 * with <code>--force-with-lease</code>.
	 *
	 * @param folder      Folder of the Git repository.
	 * @param branch      Branch to push, to the same branch in the repository.
	 * @param expected    Commit the repository's branch must be at, replaced even
	 *                    losing what it has that this has not, or
	 *                    {@link #NOT_THERE} for a branch that must not be there.
	 * @param repository  Address of the repository.
	 * @param region      {@link Region} of the repository.
	 * @param credentials {@link AwsCredentials}.
	 * @param certificate Certificate to trust, such as AWS Emulator's, or
	 *                    <code>null</code> for the system's.
	 * @return {@link Result}, {@link Status#REJECTED} when the repository's
	 *         branch is not as expected.
	 * @throws IOException If Git can not be run.
	 */
	public static Result pushLeased(Path folder, String branch, String expected, URI repository, Region region,
			AwsCredentials credentials, Path certificate) throws IOException {
		Ran ran = git(folder, repository, region, credentials, certificate, "push", "--porcelain",
				lease(branch, expected), repository.toString(), "refs/heads/" + branch + ":refs/heads/" + branch);
		return pushed(ran, branch, Status.PUSHED);
	}

	/**
	 * Expected for a branch that must not be there.
	 */
	public static final String NOT_THERE = "";

	/**
	 * Obtains the option for Git to push only if the repository's branch is as
	 * expected.
	 */
	private static String lease(String branch, String expected) {
		if ((expected == null) || (!NOT_THERE.equals(expected) && !expected.matches("[0-9a-f]{40}"))) {
			throw new IllegalArgumentException("Expected must be a commit, or not there, for " + branch);
		}
		return "--force-with-lease=refs/heads/" + branch + ":" + expected;
	}

	/**
	 * Obtains the {@link Result} of a push, refused as a line starting with !.
	 */
	private static Result pushed(Ran ran, String branch, Status success) {
		if (ran.exit() == 0) {
			return new Result(success, ran.said());
		}
		for (String line : ran.said().split("\n")) {
			if (line.startsWith("!\t") && line.contains("refs/heads/" + branch)) {
				return new Result(Status.REJECTED, ran.said());
			}
		}
		return new Result(Status.FAILED, ran.said());
	}

	/**
	 * Deletes a branch only if it is still as last seen, as for the release
	 * branch, so a lock another computer took meanwhile is never deleted. One
	 * not there is already deleted.
	 *
	 * @param folder      Folder of a Git repository, to run Git in.
	 * @param branch      Branch to delete in the repository.
	 * @param expected    Commit the repository's branch must be at.
	 * @param repository  Address of the repository.
	 * @param region      {@link Region} of the repository.
	 * @param credentials {@link AwsCredentials}.
	 * @param certificate Certificate to trust, such as AWS Emulator's, or
	 *                    <code>null</code> for the system's.
	 * @return {@link Result}, {@link Status#REJECTED} when the repository's
	 *         branch is not as expected.
	 * @throws IOException If Git can not be run.
	 */
	public static Result deleteLeased(Path folder, String branch, String expected, URI repository, Region region,
			AwsCredentials credentials, Path certificate) throws IOException {
		if (NOT_THERE.equals(expected)) {
			throw new IllegalArgumentException("Expected must be a commit, to delete " + branch);
		}
		String option = lease(branch, expected);
		Ran listed = git(folder, repository, region, credentials, certificate, "ls-remote", "--heads",
				repository.toString(), "refs/heads/" + branch);
		if (listed.exit() != 0) {
			return new Result(Status.FAILED, listed.said());
		}
		if (!listed.said().contains("refs/heads/" + branch)) {
			return new Result(Status.DELETED, listed.said());
		}
		Ran ran = git(folder, repository, region, credentials, certificate, "push", "--porcelain", option,
				repository.toString(), ":refs/heads/" + branch);
		return pushed(ran, branch, Status.DELETED);
	}

	/**
	 * Deletes a branch. One not there is already deleted.
	 *
	 * @param folder      Folder of a Git repository, to run Git in.
	 * @param branch      Branch to delete in the repository.
	 * @param repository  Address of the repository.
	 * @param region      {@link Region} of the repository.
	 * @param credentials {@link AwsCredentials}.
	 * @param certificate Certificate to trust, such as AWS Emulator's, or
	 *                    <code>null</code> for the system's.
	 * @return {@link Result}.
	 * @throws IOException If Git can not be run.
	 */
	public static Result delete(Path folder, String branch, URI repository, Region region, AwsCredentials credentials,
			Path certificate) throws IOException {
		Ran listed = git(folder, repository, region, credentials, certificate, "ls-remote", "--heads",
				repository.toString(), "refs/heads/" + branch);
		if (listed.exit() != 0) {
			return new Result(Status.FAILED, listed.said());
		}
		if (!listed.said().contains("refs/heads/" + branch)) {
			return new Result(Status.DELETED, listed.said());
		}
		Ran ran = git(folder, repository, region, credentials, certificate, "push", "--porcelain",
				repository.toString(), ":refs/heads/" + branch);
		return new Result((ran.exit() == 0) ? Status.DELETED : Status.FAILED, ran.said());
	}

	/**
	 * Where a fetched branch is kept, followed by its name, so the folder's own
	 * branches are left as they are.
	 */
	public static final String FETCHED_PREFIX = "refs/remotes/codecommit/";

	/**
	 * Fetches a branch, into {@link #FETCHED_PREFIX} and its name, replacing what
	 * was fetched before.
	 *
	 * @param folder      Folder of the Git repository.
	 * @param branch      Branch to fetch.
	 * @param repository  Address of the repository.
	 * @param region      {@link Region} of the repository.
	 * @param credentials {@link AwsCredentials}.
	 * @param certificate Certificate to trust, such as AWS Emulator's, or
	 *                    <code>null</code> for the system's.
	 * @return {@link Result}.
	 * @throws IOException If Git can not be run.
	 */
	public static Result fetch(Path folder, String branch, URI repository, Region region, AwsCredentials credentials,
			Path certificate) throws IOException {
		// Whether there is the branch, as fetching one not there fails like any failure
		Ran listed = git(folder, repository, region, credentials, certificate, "ls-remote", "--heads",
				repository.toString(), "refs/heads/" + branch);
		if (listed.exit() != 0) {
			return new Result(Status.FAILED, listed.said());
		}
		if (!listed.said().contains("refs/heads/" + branch)) {
			return new Result(Status.NOT_FOUND, listed.said());
		}
		Ran ran = git(folder, repository, region, credentials, certificate, "fetch", "--no-tags", "--force",
				repository.toString(), "refs/heads/" + branch + ":" + FETCHED_PREFIX + branch);
		return new Result((ran.exit() == 0) ? Status.FETCHED : Status.FAILED, ran.said());
	}

	/**
	 * What Git said, and how it ended.
	 */
	/**
	 * Saves every branch of the repository into a Git bundle, so a save keeps
	 * the code as it is where the code is kept, including any branch another
	 * computer pushed.
	 *
	 * @param bundle      Bundle file to write.
	 * @param repository  Address of the repository over HTTPS.
	 * @param region      Region of the repository.
	 * @param credentials Credentials to sign with.
	 * @param certificate Certificate to trust, or <code>null</code>.
	 * @return {@link Result}: {@link Status#FETCHED} once saved, or
	 *         {@link Status#NOT_FOUND} when it has no branch, so nothing is
	 *         written.
	 * @throws IOException If fails to run Git.
	 */
	public static Result bundle(Path bundle, URI repository, Region region, AwsCredentials credentials,
			Path certificate) throws IOException {
		Path bare = Files.createTempDirectory("officebuild-save");
		try {
			Ran init = plain(bare, "init", "--quiet", "--bare");
			if (init.exit() != 0) {
				return new Result(Status.FAILED, init.said());
			}
			Ran fetched = git(bare, repository, region, credentials, certificate, "fetch", "--no-tags", "--force",
					repository.toString(), "+refs/heads/*:refs/heads/*");
			if (fetched.exit() != 0) {
				return new Result(Status.FAILED, fetched.said());
			}
			if (plain(bare, "for-each-ref", "refs/heads").said().isBlank()) {
				return new Result(Status.NOT_FOUND, fetched.said());
			}
			Ran bundled = plain(bare, "bundle", "create", bundle.toAbsolutePath().toString(), "--branches");
			return new Result((bundled.exit() == 0) ? Status.FETCHED : Status.FAILED, bundled.said());
		} finally {
			delete(bare);
		}
	}

	/**
	 * Pushes every branch of a bundle {@link #bundle} saved into the
	 * repository, replacing any of the same name.
	 *
	 * @param bundle      Bundle file.
	 * @param repository  Address of the repository over HTTPS.
	 * @param region      Region of the repository.
	 * @param credentials Credentials to sign with.
	 * @param certificate Certificate to trust, or <code>null</code>.
	 * @return {@link Result}: {@link Status#PUSHED} once pushed.
	 * @throws IOException If fails to run Git.
	 */
	public static Result pushBundle(Path bundle, URI repository, Region region, AwsCredentials credentials,
			Path certificate) throws IOException {
		Path bare = Files.createTempDirectory("officebuild-restore");
		try {
			Ran init = plain(bare, "init", "--quiet", "--bare");
			if (init.exit() != 0) {
				return new Result(Status.FAILED, init.said());
			}
			Ran fetched = plain(bare, "fetch", "--quiet", "--no-tags", bundle.toAbsolutePath().toString(),
					"+refs/heads/*:refs/heads/*");
			if (fetched.exit() != 0) {
				return new Result(Status.FAILED, fetched.said());
			}
			Ran pushed = git(bare, repository, region, credentials, certificate, "push", "--porcelain",
					repository.toString(), "+refs/heads/*:refs/heads/*");
			return new Result((pushed.exit() == 0) ? Status.PUSHED : Status.FAILED, pushed.said());
		} finally {
			delete(bare);
		}
	}

	/**
	 * Obtains the commit of a branch in a bundle {@link #bundle} saved.
	 *
	 * @param bundle Bundle file.
	 * @param branch Branch.
	 * @return Commit, or <code>null</code> if the bundle has no such branch.
	 * @throws IOException If fails to run Git.
	 */
	public static String bundleHead(Path bundle, String branch) throws IOException {
		Ran listed = plain(bundle.toAbsolutePath().getParent(), "bundle", "list-heads",
				bundle.toAbsolutePath().toString(), "refs/heads/" + branch);
		if (listed.exit() != 0) {
			throw new IOException("The saved code could not be read: " + listed.said());
		}
		for (String line : listed.said().split("\n")) {
			String[] parts = line.strip().split("\\s+");
			if ((parts.length == 2) && parts[1].equals("refs/heads/" + branch)) {
				return parts[0];
			}
		}
		return null;
	}

	/**
	 * Runs Git on this computer only, reaching no repository.
	 */
	private static Ran plain(Path folder, String... arguments) throws IOException {
		List<String> command = new ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true).start();
		process.getOutputStream().close();
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (InputStream input = process.getInputStream()) {
			input.transferTo(output);
		}
		try {
			return new Ran(process.waitFor(), output.toString(StandardCharsets.UTF_8));
		} catch (InterruptedException ex) {
			process.destroy();
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted running Git", ex);
		}
	}

	private static void delete(Path folder) throws IOException {
		try (java.util.stream.Stream<Path> paths = Files.walk(folder)) {
			for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(path);
			}
		}
	}

	private record Ran(int exit, String said) {
	}

	/**
	 * Runs Git with the repository, signed in with the credentials, never asking.
	 */
	private static Ran git(Path folder, URI repository, Region region, AwsCredentials credentials, Path certificate,
			String... arguments) throws IOException {
		List<String> command = new ArrayList<>(List.of("git", "-c", "credential.helper=", "-c",
				"credential.helper=" + CREDENTIAL_HELPER));
		if (certificate != null) {
			command.addAll(List.of("-c", "http.sslCAInfo=" + certificate.toAbsolutePath()));
		}
		command.addAll(List.of(arguments));
		ProcessBuilder builder = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true);
		Map<String, String> environment = builder.environment();
		environment.put("GIT_TERMINAL_PROMPT", "0");
		environment.put(USERNAME_VARIABLE, username(credentials));
		environment.put(PASSWORD_VARIABLE, password(repository, region, credentials, Instant.now()));
		Process process = builder.start();
		process.getOutputStream().close();
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (InputStream input = process.getInputStream()) {
			input.transferTo(output);
		}
		try {
			return new Ran(process.waitFor(), output.toString(StandardCharsets.UTF_8));
		} catch (InterruptedException ex) {
			process.destroy();
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted running Git with " + repository, ex);
		}
	}

}
