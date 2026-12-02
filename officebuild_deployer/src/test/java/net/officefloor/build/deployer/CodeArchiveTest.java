package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the {@link CodeArchive}.
 *
 * @author Daniel Sagenschneider
 */
public class CodeArchiveTest {

	@Test
	public void classesAtTopLibrariesInLib(@TempDir Path directory) throws Exception {
		Path classes = directory.resolve("classes");
		Files.createDirectories(classes.resolve("com/example"));
		Files.writeString(classes.resolve("com/example/App.class"), "app");
		Files.writeString(classes.resolve("application.properties"), "a=1");
		Path library = directory.resolve("library-1.0.jar");
		Files.writeString(library, "library");
		Path other = directory.resolve("other");
		Files.createDirectories(other);
		Files.writeString(other.resolve("application.properties"), "a=2"); // first wins

		Path archive = CodeArchive.write(List.of(classes, library, other, directory.resolve("missing.jar")),
				directory.resolve("out/app.zip"));
		List<String> entries = new ArrayList<>();
		try (ZipFile zip = new ZipFile(archive.toFile())) {
			zip.stream().forEach((entry) -> entries.add(entry.getName()));
			assertEquals("a=1", new String(zip.getInputStream(zip.getEntry("application.properties")).readAllBytes()));
		}
		Collections.sort(entries);
		assertEquals(List.of("application.properties", "com/example/App.class", "lib/library-1.0.jar"), entries);
	}

	@Test
	public void sameBuildSameArchive(@TempDir Path directory) throws Exception {
		Path classes = directory.resolve("classes");
		Files.createDirectories(classes);
		Files.writeString(classes.resolve("App.class"), "app");
		byte[] first = Files.readAllBytes(CodeArchive.write(List.of(classes), directory.resolve("first.zip")));
		Files.setLastModifiedTime(classes.resolve("App.class"), java.nio.file.attribute.FileTime.fromMillis(0));
		byte[] second = Files.readAllBytes(CodeArchive.write(List.of(classes), directory.resolve("second.zip")));
		assertArrayEquals(first, second, "Unchanged code is not uploaded again");
	}

}
