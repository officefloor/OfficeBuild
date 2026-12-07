package net.officefloor.build.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Runs Git in a project.
 *
 * @author Daniel Sagenschneider
 */
class Git {

	/**
	 * Longest Git may take.
	 */
	private static final long TIMEOUT_MINUTES = 5;

	/**
	 * What Git did.
	 *
	 * @param exit   Exit code.
	 * @param output What it wrote.
	 */
	record Result(int exit, String output) {

		boolean isSuccess() {
			return this.exit == 0;
		}
	}

	/**
	 * Runs Git.
	 *
	 * @param folder    Folder to run in.
	 * @param arguments Arguments.
	 * @return {@link Result}.
	 * @throws IOException          If Git can not be run.
	 * @throws InterruptedException If interrupted.
	 */
	static Result run(Path folder, String... arguments) throws IOException, InterruptedException {
		List<String> command = new ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true).start();
		process.getOutputStream().close();
		byte[] output = process.getInputStream().readAllBytes();
		if (!process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
			process.destroyForcibly();
			return new Result(-1, "Git took too long");
		}
		return new Result(process.exitValue(), new String(output, StandardCharsets.UTF_8).strip());
	}

	/**
	 * Deletes a folder and all in it, if there.
	 *
	 * @param folder Folder.
	 * @throws IOException If fails to delete.
	 */
	static void delete(Path folder) throws IOException {
		if (!Files.exists(folder, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
			return;
		}
		try (Stream<Path> paths = Files.walk(folder)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.delete(path);
			}
		}
	}

}
