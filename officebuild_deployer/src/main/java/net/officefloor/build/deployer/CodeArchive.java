package net.officefloor.build.deployer;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * <p>
 * Writes a function's code archive as Lambda's Java runtime loads it: the
 * application's classes at the top, and each library in <code>lib/</code>.
 * <p>
 * The archive is the same for the same build, with its entries in order and
 * fixed times, so unchanged code is named the same and not uploaded again.
 *
 * @author Daniel Sagenschneider
 */
public class CodeArchive {

	/**
	 * Time of every entry, so the archive depends only on its content.
	 */
	private static final FileTime FIXED_TIME = FileTime.fromMillis(315532800000L); // 1980-01-01

	/**
	 * Writes the archive.
	 *
	 * @param classPath Class path of the application: folders of classes, and
	 *                  library jars. Other entries are left out.
	 * @param archive   Archive to write.
	 * @return The archive.
	 * @throws IOException If fails to write.
	 */
	public static Path write(List<Path> classPath, Path archive) throws IOException {
		Files.createDirectories(archive.toAbsolutePath().getParent());
		Path temporary = archive.resolveSibling(archive.getFileName() + ".tmp");
		Set<String> written = new HashSet<>();
		try (OutputStream file = Files.newOutputStream(temporary); ZipOutputStream zip = new ZipOutputStream(file)) {
			for (Path entry : classPath) {
				if (Files.isDirectory(entry)) {
					List<Path> files;
					try (Stream<Path> walk = Files.walk(entry)) {
						files = new ArrayList<>(walk.filter(Files::isRegularFile).toList());
					}
					files.sort(null);
					for (Path classFile : files) {
						add(zip, written, entry.relativize(classFile).toString().replace('\\', '/'), classFile);
					}
				} else if (Files.isRegularFile(entry) && entry.getFileName().toString().endsWith(".jar")) {
					add(zip, written, "lib/" + entry.getFileName(), entry);
				}
			}
		}
		Files.move(temporary, archive, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		return archive;
	}

	private static void add(ZipOutputStream zip, Set<String> written, String name, Path file) throws IOException {
		if (!written.add(name)) {
			return; // first on the class path wins, as when running
		}
		ZipEntry entry = new ZipEntry(name);
		entry.setCreationTime(FIXED_TIME);
		entry.setLastModifiedTime(FIXED_TIME);
		entry.setLastAccessTime(FIXED_TIME);
		entry.setTime(FIXED_TIME.toMillis());
		zip.putNextEntry(entry);
		Files.copy(file, zip);
		zip.closeEntry();
	}

	/**
	 * All access is static.
	 */
	private CodeArchive() {
	}

}
