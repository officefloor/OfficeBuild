package net.officefloor.build.quality;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * <p>
 * Checks the quality of an application's front end: formats its code with
 * Prettier, then checks it with ESLint.
 * <p>
 * The checker, <code>quality.js</code>, and its packages are held here, never
 * in the application, so the code checked can not change the rules. It is
 * installed once with pnpm, from its lock file, in a folder named by what it
 * holds. Where the checker is already installed, such as in OfficeAssistant's
 * image, {@link #INSTALLED} names its folder, so nothing is installed.
 *
 * @author Daniel Sagenschneider
 */
public class WebQuality {

	/**
	 * Environment variable naming the folder the checker is already installed
	 * in.
	 */
	public static final String INSTALLED = "OFFICEBUILD_QUALITY_WEB";

	/**
	 * The checker's files, on the class path.
	 */
	public static final String RESOURCES = "net/officefloor/build/quality/web/";

	/**
	 * The checker's files.
	 */
	public static final List<String> FILES = List.of("quality.js", "coverage.js", "migrations.js", "package.json",
			"pnpm-lock.yaml");

	/**
	 * The checker's script.
	 */
	public static final String SCRIPT = "quality.js";

	private static final String FORMATTED_LINE = "OFFICEBUILD_FORMATTED ";

	private static final String PROBLEM_LINE = "OFFICEBUILD_PROBLEM ";

	private static final String MORE_LINE = "OFFICEBUILD_MORE ";

	private static final String LINES_LINE = "OFFICEBUILD_LINES ";

	/**
	 * Works out which lines the tests ran.
	 */
	private static final String COVERAGE_SCRIPT = "coverage.js";

	/**
	 * Checks the database's migrations hold only what Aurora DSQL accepts.
	 */
	private static final String MIGRATIONS_SCRIPT = "migrations.js";

	/**
	 * Lines of output given when the checker could not check.
	 */
	private static final int MOST_LINES = 20;

	/**
	 * Runs a command.
	 */
	@FunctionalInterface
	public interface Commands {

		/**
		 * Runs the command in the folder.
		 *
		 * @param folder  Folder to run it in.
		 * @param command Command and its arguments.
		 * @param output  Receives each line of its output.
		 * @return Exit code.
		 * @throws IOException          If fails to start it.
		 * @throws InterruptedException If interrupted waiting for it.
		 */
		int run(Path folder, List<String> command, Consumer<String> output) throws IOException, InterruptedException;
	}

	/**
	 * Runs commands as processes.
	 */
	public static final Commands PROCESSES = (folder, command, output) -> {
		Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true).start();
		try (BufferedReader reader = new BufferedReader(
				new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				output.accept(line);
			}
		}
		return process.waitFor();
	};

	/**
	 * What the check found.
	 *
	 * @param formatted Files formatted, relative to the application's folder.
	 * @param problems  Problems, at most those the checker gives.
	 * @param more      How many more problems there are than given.
	 */
	public record Answer(List<String> formatted, List<Problem> problems, int more) {

		/**
		 * Whether no problem was found.
		 *
		 * @return <code>true</code> when none.
		 */
		public boolean isPassed() {
			return this.problems.isEmpty();
		}
	}

	private final Commands commands;

	private final Path installed;

	/**
	 * Instantiate.
	 *
	 * @param commands  Runs the commands.
	 * @param installed Folder the checker is installed in.
	 */
	public WebQuality(Commands commands, Path installed) {
		this.commands = commands;
		this.installed = installed;
	}

	/**
	 * Obtains the checker, installing it if not yet installed.
	 *
	 * @param home     Home folder, under which it is installed, unless
	 *                 {@link #INSTALLED} names where it is.
	 * @param commands Runs the commands.
	 * @param progress Receives what is being done.
	 * @return {@link WebQuality}.
	 * @throws IOException          If fails to install it.
	 * @throws InterruptedException If interrupted installing it.
	 */
	public static WebQuality install(Path home, Commands commands, Consumer<String> progress)
			throws IOException, InterruptedException {
		String named = System.getenv(INSTALLED);
		if ((named != null) && !named.isBlank()) {
			Path folder = Path.of(named);
			if (!Files.isRegularFile(folder.resolve(SCRIPT))) {
				throw new IOException(INSTALLED + " names " + folder + ", which holds no " + SCRIPT);
			}
			return new WebQuality(commands, folder);
		}

		// Named by what it holds, so a changed checker is installed afresh
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (String file : FILES) {
			files.put(file, resource(file));
		}
		Path folder = home.resolve(".officebuild").resolve("quality").resolve("web").resolve(digest(files));
		Files.createDirectories(folder);
		try (FileChannel channel = FileChannel.open(folder.resolve(".lock"), StandardOpenOption.CREATE,
				StandardOpenOption.WRITE); FileLock lock = channel.lock()) {
			// pnpm writes .modules.yaml when an install finishes, so one stopped part way is installed again
			if (!Files.isRegularFile(folder.resolve("node_modules").resolve(".modules.yaml"))) {
				for (Map.Entry<String, byte[]> file : files.entrySet()) {
					Files.write(folder.resolve(file.getKey()), file.getValue());
				}
				progress.accept("Installing the front end's checker");
				List<String> output = new ArrayList<>();
				int exit = commands.run(folder,
						List.of("pnpm", "install", "--frozen-lockfile", "--prod", "--ignore-scripts"), output::add);
				if (exit != 0) {
					throw new IOException("Installing the front end's checker failed: " + tail(output));
				}
			}
		}
		return new WebQuality(commands, folder);
	}

	/**
	 * Obtains the folder the checker is installed in.
	 *
	 * @return Folder the checker is installed in.
	 */
	public Path getInstalled() {
		return this.installed;
	}

	/**
	 * Formats the front end's code, then checks it.
	 *
	 * @param root     Application's folder, which the files are relative to.
	 * @param frontEnd Front end's folder.
	 * @return {@link Answer}.
	 * @throws IOException          If it could not be checked.
	 * @throws InterruptedException If interrupted checking.
	 */
	public Answer check(Path root, Path frontEnd) throws IOException, InterruptedException {
		return this.run(root, frontEnd, SCRIPT, "The front end", "The front end's checker");
	}

	/**
	 * Checks the database's migrations hold only what Aurora DSQL accepts, with
	 * AWS's dsql-lint, each as the one transaction Flyway runs it in.
	 *
	 * @param root       Application's folder, which the files are relative to.
	 * @param migrations Folder of the migrations.
	 * @return {@link Answer}, formatting nothing.
	 * @throws IOException          If they could not be checked.
	 * @throws InterruptedException If interrupted checking.
	 */
	public Answer migrations(Path root, Path migrations) throws IOException, InterruptedException {
		return this.run(root, migrations, MIGRATIONS_SCRIPT, "The migrations", "The migrations' checker");
	}

	private Answer run(Path root, Path checked, String script, String what, String checker)
			throws IOException, InterruptedException {
		Path folder = checked.toAbsolutePath().normalize();
		Path from = root.toAbsolutePath().normalize();
		String prefix = folder.startsWith(from) && !folder.equals(from)
				? from.relativize(folder).toString().replace('\\', '/') + "/"
				: "";
		List<String> output = new ArrayList<>();
		int exit = this.commands.run(folder,
				List.of("node", this.installed.resolve(script).toAbsolutePath().toString(), folder.toString()),
				output::add);
		if ((exit != 0) && (exit != 1)) {
			throw new IOException(what + " could not be checked: " + tail(output));
		}
		List<String> formatted = new ArrayList<>();
		List<Problem> problems = new ArrayList<>();
		int more = 0;
		for (String line : output) {
			if (line.startsWith(FORMATTED_LINE)) {
				formatted.add(prefix + line.substring(FORMATTED_LINE.length()));
			} else if (line.startsWith(PROBLEM_LINE)) {
				String[] parts = line.substring(PROBLEM_LINE.length()).split("\t", 4);
				if (parts.length == 4) {
					problems.add(new Problem(prefix + parts[0], number(parts[1]), parts[2], parts[3]));
				}
			} else if (line.startsWith(MORE_LINE)) {
				more = number(line.substring(MORE_LINE.length()));
			}
		}
		if ((exit == 1) && problems.isEmpty()) {
			throw new IOException(checker + " failed without saying why: " + tail(output));
		}
		return new Answer(formatted, problems, more);
	}

	/**
	 * Works out which lines of the front end's code its tests ran, from what
	 * the template's Playwright fixture measured, and its build's source maps.
	 *
	 * @param root     Application's folder, which the files are relative to.
	 * @param frontEnd Front end's folder, with its built files in
	 *                 <code>dist</code>.
	 * @param measures Folder of what was measured.
	 * @return For each file, whether each line holding code was run.
	 * @throws IOException          If it could not be worked out.
	 * @throws InterruptedException If interrupted.
	 */
	public Map<String, Map<Integer, Boolean>> coverage(Path root, Path frontEnd, Path measures)
			throws IOException, InterruptedException {
		Path folder = frontEnd.toAbsolutePath().normalize();
		Path from = root.toAbsolutePath().normalize();
		String prefix = folder.startsWith(from) && !folder.equals(from)
				? from.relativize(folder).toString().replace('\\', '/') + "/"
				: "";
		List<String> output = new ArrayList<>();
		int exit = this.commands.run(folder, List.of("node", this.installed.resolve(COVERAGE_SCRIPT).toAbsolutePath()
				.toString(), folder.toString(), measures.toAbsolutePath().toString()), output::add);
		if (exit != 0) {
			throw new IOException("What the front end's tests ran could not be worked out: " + tail(output));
		}
		Map<String, Map<Integer, Boolean>> lines = new java.util.TreeMap<>();
		for (String line : output) {
			if (line.startsWith(LINES_LINE)) {
				String[] parts = line.substring(LINES_LINE.length()).split("\t", -1);
				if (parts.length == 3) {
					Map<Integer, Boolean> ran = new java.util.TreeMap<>();
					numbers(parts[1]).forEach((number) -> ran.put(number, true));
					numbers(parts[2]).forEach((number) -> ran.put(number, false));
					lines.put(prefix + parts[0], ran);
				}
			}
		}
		return lines;
	}

	private static List<Integer> numbers(String list) {
		List<Integer> numbers = new ArrayList<>();
		for (String each : list.split(",")) {
			if (!each.isBlank()) {
				numbers.add(number(each));
			}
		}
		return numbers;
	}

	private static int number(String text) {
		try {
			return Integer.parseInt(text.strip());
		} catch (NumberFormatException ex) {
			return 0;
		}
	}

	private static String tail(List<String> output) {
		return String.join("\n", output.subList(Math.max(0, output.size() - MOST_LINES), output.size()));
	}

	private static byte[] resource(String file) throws IOException {
		try (InputStream input = WebQuality.class.getClassLoader().getResourceAsStream(RESOURCES + file)) {
			if (input == null) {
				throw new IOException("No " + RESOURCES + file);
			}
			return input.readAllBytes();
		}
	}

	private static String digest(Map<String, byte[]> files) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			for (Map.Entry<String, byte[]> file : files.entrySet()) {
				digest.update(file.getKey().getBytes(StandardCharsets.UTF_8));
				digest.update(file.getValue());
			}
			return HexFormat.of().formatHex(digest.digest()).substring(0, 16);
		} catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
