package net.officefloor.build.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests finding the lines changed since a commit.
 *
 * @author Daniel Sagenschneider
 */
public class ChangedLinesTest {

	@TempDir
	Path folder;

	@Test
	public void linesChangedCommittedOrNot() throws Exception {
		this.write("app/Orders.java", "a\nb\nc\nd\n");
		this.write("app/Removed.java", "gone\n");
		this.write(".gitignore", "target/\n");
		this.git("init", "--quiet", "--initial-branch=main");
		this.commit();
		String since = this.git("rev-parse", "HEAD").strip();

		// Changed and committed, changed and not, added and not known to Git, removed, and ignored
		this.write("app/Orders.java", "a\nB\nc\nd\ne\n");
		this.commit();
		this.write("app/Orders.java", "a\nB\nc\nD\ne\n");
		this.write("web/src/new.ts", "one\ntwo\n");
		Files.delete(this.folder.resolve("app/Removed.java"));
		this.write("target/Built.java", "built\n");
		Files.write(this.folder.resolve("web/src/image.png"), new byte[] { (byte) 0xff, '\n', (byte) 0xfe });

		assertEquals(Map.of("app/Orders.java", Set.of(2, 4, 5), "web/src/new.ts", Set.of(1, 2), "web/src/image.png",
				Set.of(1, 2)),
				ChangedLines.since(this.folder, since));
	}

	@Test
	public void onlyACommit() throws Exception {
		this.git("init", "--quiet", "--initial-branch=main");
		for (String since : List.of("--output=x", "", "no-such-commit")) {
			assertThrows(IOException.class, () -> ChangedLines.since(this.folder, since), since);
		}
		assertThrows(IOException.class, () -> ChangedLines.since(this.folder, null));
	}

	private void write(String file, String content) throws Exception {
		Path path = this.folder.resolve(file);
		Files.createDirectories(path.getParent());
		Files.writeString(path, content);
	}

	private void commit() throws Exception {
		this.git("add", "--all");
		this.git("-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "--quiet", "--message", "Change");
	}

	private String git(String... arguments) throws Exception {
		List<String> command = new java.util.ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		Process process = new ProcessBuilder(command).directory(this.folder.toFile()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes());
		assertEquals(0, process.waitFor(), output);
		return output;
	}

}
