package net.officefloor.build.maven.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * <p>
 * Keeps the usage lines of the application's history: what the person did
 * while trying each prompt's change, beside its prompt, such as
 * <code>changes/&lt;change&gt;/0003.usage.jsonl</code>.
 * <p>
 * Each usage line the application writes gets the <code>change</code> and
 * <code>prompt</code> being tried, and its <code>time</code>, so a query can
 * ask what was done after any one prompt. The emulator starts empty, so the
 * lines kept are put back into the log group after each start.
 *
 * @author Daniel Sagenschneider
 */
public class UsageFiles {

	/**
	 * Ending of a usage file.
	 */
	public static final String USAGE_SUFFIX = ".usage.jsonl";

	/**
	 * Kinds of usage line, as OfficeCloud's <code>UsageEndpoint</code> writes.
	 */
	private static final Set<String> USAGE_TYPES = Set.of("page", "action", "timing", "error");

	/**
	 * Names of a change and of a prompt: no folders, nothing hidden.
	 */
	private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * A prompt of a change.
	 */
	public static class Prompt {

		private final String change;

		private final String prompt;

		/**
		 * Parses a prompt.
		 *
		 * @param value Prompt, as <code>&lt;change&gt;/&lt;prompt&gt;</code>, such
		 *              as <code>2026-12-04T10-15-00Z/0003</code>.
		 * @return {@link Prompt}.
		 * @throws IllegalArgumentException If not a change and prompt.
		 */
		public static Prompt parse(String value) throws IllegalArgumentException {
			String[] parts = (value == null) ? new String[0] : value.split("/");
			if ((parts.length != 2) || !NAME.matcher(parts[0]).matches() || !NAME.matcher(parts[1]).matches()) {
				throw new IllegalArgumentException("A prompt is given as <change>/<prompt>, not " + value);
			}
			return new Prompt(parts[0], parts[1]);
		}

		private Prompt(String change, String prompt) {
			this.change = change;
			this.prompt = prompt;
		}

		/**
		 * Obtains the change.
		 *
		 * @return Change.
		 */
		public String getChange() {
			return this.change;
		}

		/**
		 * Obtains the prompt.
		 *
		 * @return Prompt.
		 */
		public String getPrompt() {
			return this.prompt;
		}

		private Path file(Path changes) {
			return changes.resolve(this.change).resolve(this.prompt + USAGE_SUFFIX);
		}
	}

	private final Path changes;

	private final String change;

	private final Prompt tried;

	private final Prompt startedFrom;

	private final Clock clock;

	/**
	 * Instantiate.
	 *
	 * @param changes     Folder of the application's changes.
	 * @param change      Change being worked on, whose usage is put back. May be
	 *                    <code>null</code>.
	 * @param tried       Prompt whose change is being tried, keeping the usage
	 *                    lines. May be <code>null</code> to keep none.
	 * @param startedFrom Prompt the change started from, whose usage is also put
	 *                    back. May be <code>null</code>.
	 * @param clock       {@link Clock} giving each line its time.
	 * @throws IllegalArgumentException If the change is not a name.
	 */
	public UsageFiles(Path changes, String change, Prompt tried, Prompt startedFrom, Clock clock)
			throws IllegalArgumentException {
		if ((change != null) && !NAME.matcher(change).matches()) {
			throw new IllegalArgumentException("Not a change: " + change);
		}
		this.changes = changes;
		this.change = change;
		this.tried = tried;
		this.startedFrom = startedFrom;
		this.clock = clock;
	}

	/**
	 * Keeps a line the application wrote, if it is a usage line.
	 *
	 * @param line Line the application wrote.
	 * @return The usage line, naming the change and prompt tried, to send to the
	 *         log group in its place. Empty if not a usage line.
	 * @throws IOException If fails to keep it.
	 */
	public Optional<String> keep(String line) throws IOException {
		if ((line == null) || !line.startsWith("{")) {
			return Optional.empty();
		}
		JsonNode node;
		try {
			node = mapper.readTree(line);
		} catch (Exception ex) {
			return Optional.empty(); // not JSON, so not usage
		}
		if (!(node instanceof ObjectNode) || !USAGE_TYPES.contains(node.path("usage").asString(""))) {
			return Optional.empty();
		}
		ObjectNode usage = (ObjectNode) node;
		if (this.tried != null) {
			usage.put("change", this.tried.change);
			usage.put("prompt", this.tried.prompt);
		}
		usage.put("time", Instant.now(this.clock).toString());
		String kept = mapper.writeValueAsString(usage);
		if (this.tried != null) {
			Path file = this.tried.file(this.changes);
			Files.createDirectories(file.getParent());
			synchronized (this) {
				Files.writeString(file, kept + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
						StandardOpenOption.APPEND);
			}
		}
		return Optional.of(kept);
	}

	/**
	 * Obtains the usage lines to put back into the log group: of every prompt of
	 * the change, of the prompt tried, and of the prompt the change started from.
	 *
	 * @return Lines, by their time.
	 * @throws IOException If fails to read.
	 */
	public List<Line> putBack() throws IOException {
		Set<Path> files = new LinkedHashSet<>();
		if (this.change != null) {
			Path folder = this.changes.resolve(this.change);
			if (Files.isDirectory(folder)) {
				try (Stream<Path> listed = Files.list(folder)) {
					listed.filter((file) -> file.getFileName().toString().endsWith(USAGE_SUFFIX)).sorted()
							.forEach(files::add);
				}
			}
		}
		for (Prompt prompt : new Prompt[] { this.startedFrom, this.tried }) {
			if (prompt != null) {
				files.add(prompt.file(this.changes));
			}
		}
		List<Line> lines = new ArrayList<>();
		for (Path file : files) {
			if (!Files.isRegularFile(file)) {
				continue;
			}
			for (String text : Files.readAllLines(file, StandardCharsets.UTF_8)) {
				if (text.isBlank()) {
					continue;
				}
				Instant time;
				try {
					time = Instant.parse(mapper.readTree(text).path("time").asString(""));
				} catch (Exception ex) {
					continue; // not a line kept here
				}
				lines.add(new Line(time, text));
			}
		}
		lines.sort((a, b) -> a.time.compareTo(b.time));
		return lines;
	}

	/**
	 * A line with its time.
	 */
	public static class Line {

		/**
		 * Time.
		 */
		public final Instant time;

		/**
		 * Text.
		 */
		public final String text;

		/**
		 * Instantiate.
		 *
		 * @param time Time.
		 * @param text Text.
		 */
		public Line(Instant time, String text) {
			this.time = time;
			this.text = text;
		}
	}

}
