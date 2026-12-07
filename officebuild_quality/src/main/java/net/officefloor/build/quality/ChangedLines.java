package net.officefloor.build.quality;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The lines changed since a commit, as the folder holds them now, committed or
 * not, with Git.
 *
 * @author Daniel Sagenschneider
 */
public class ChangedLines {

	/**
	 * A revision, never an option.
	 */
	private static final Pattern REVISION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_./~^-]{0,199}");

	/**
	 * A hunk's lines in the folder now.
	 */
	private static final Pattern HUNK = Pattern.compile("^@@ -\\S+ \\+(\\d+)(?:,(\\d+))? @@");

	/**
	 * Obtains the lines changed since a commit.
	 *
	 * @param root  Folder of the Git repository.
	 * @param since Commit, or other revision.
	 * @return For each file changed or added, relative to the folder, its lines
	 *         added or changed. A file removed is left out.
	 * @throws IOException If Git fails, such as for a revision not found.
	 */
	public static Map<String, Set<Integer>> since(Path root, String since) throws IOException {
		if ((since == null) || !REVISION.matcher(since).matches()) {
			throw new IOException("Not a commit: " + since);
		}
		Map<String, Set<Integer>> changed = new TreeMap<>();

		// Changed since, committed or not
		String file = null;
		for (String line : git(root, "diff", "--no-color", "--no-ext-diff", "--unified=0", "--no-renames", since,
				"--")) {
			if (line.startsWith("+++ ")) {
				String path = line.substring("+++ ".length());
				file = path.startsWith("b/") ? path.substring("b/".length()) : null;
			} else if ((file != null) && line.startsWith("@@")) {
				Matcher hunk = HUNK.matcher(line);
				if (hunk.find()) {
					int start = Integer.parseInt(hunk.group(1));
					int count = (hunk.group(2) == null) ? 1 : Integer.parseInt(hunk.group(2));
					Set<Integer> lines = changed.computeIfAbsent(file, (key) -> new TreeSet<>());
					for (int number = start; number < start + count; number++) {
						lines.add(number);
					}
				}
			}
		}

		// Added and not yet known to Git, so every line
		for (String added : git(root, "ls-files", "--others", "--exclude-standard")) {
			Path path = root.resolve(added);
			if (Files.isRegularFile(path)) {
				// Counted from the bytes, as the file may not be text
				byte[] content = Files.readAllBytes(path);
				int count = 0;
				for (byte each : content) {
					if (each == '\n') {
						count++;
					}
				}
				if ((content.length > 0) && (content[content.length - 1] != '\n')) {
					count++;
				}
				Set<Integer> lines = new TreeSet<>();
				for (int number = 1; number <= count; number++) {
					lines.add(number);
				}
				changed.put(added, lines);
			}
		}
		return changed;
	}

	private static List<String> git(Path root, String... arguments) throws IOException {
		List<String> command = new ArrayList<>(List.of("git", "-c", "core.quotepath=off"));
		command.addAll(List.of(arguments));
		Process process = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).start();
		List<String> lines = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines()
				.toList();
		try {
			if (process.waitFor() != 0) {
				throw new IOException("git " + arguments[0] + " failed: " + String.join("\n", lines));
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted running git", ex);
		}
		return lines;
	}

}
