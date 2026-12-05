package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link Seeding}, with a stand in for Maven unpacking the template.
 *
 * @author Daniel Sagenschneider
 */
public class SeedingTest {

	private static final Template TEMPLATE = new Template("net.officefloor.build", "template", "1.2.3", "3.8.1",
			"2.0.0", "1.65.2", "1.2.3");

	/**
	 * Where Maven was run.
	 */
	private final List<Path> ranIn = new ArrayList<>();

	/**
	 * Stand in for Maven, writing a small template into the output folder.
	 */
	private Maven unpacking(String vitePluginVersion) {
		return (folder, arguments, environment, output) -> {
			this.ranIn.add(folder);
			assertEquals(TEMPLATE.unpackArguments(Path.of(arguments.get(3).substring("-DoutputDirectory=".length()))),
					arguments);
			Path out = Path.of(arguments.get(3).substring("-DoutputDirectory=".length()));
			Files.createDirectories(out.resolve("app"));
			Files.createDirectories(out.resolve("web"));
			Files.writeString(out.resolve("pom.xml"), "<project><properties>"
					+ "<officebuild-version>1.0.0-SNAPSHOT</officebuild-version></properties></project>");
			Files.writeString(out.resolve("app/pom.xml"),
					"<project><build><plugins><plugin><artifactId>officebuild-maven-plugin</artifactId>"
							+ "<configuration><application>application</application></configuration>"
							+ "</plugin></plugins></build></project>");
			Files.writeString(out.resolve("web/package.json"),
					"{ \"devDependencies\": { \"@officefloor/officecloud-vite\": \"" + vitePluginVersion + "\" } }");
			return 0;
		};
	}

	@Test
	public void seeds(@TempDir Path work) throws Exception {
		assertEquals(Seeding.Status.SEEDED, new Seeding(TEMPLATE, this.unpacking("2.0.0")).seed(work, "cake-orders",
				(line) -> {
				}));
		Path folder = work.resolve("cake-orders");
		assertTrue(Files.readString(folder.resolve("pom.xml")).contains("<officebuild-version>1.2.3</officebuild-version>"));
		assertEquals("cake-orders", Project.find(folder).getApplication());
		assertEquals(List.of(folder), this.folders(work), "Only the application, as Maven ran elsewhere");
		assertFalse(Files.exists(this.ranIn.get(0)), "Maven's folder is removed");
	}

	@Test
	public void nameNotValid(@TempDir Path work) {
		Seeding seeding = new Seeding(TEMPLATE, this.unpacking("2.0.0"));
		for (String name : new String[] { null, "", "Cake", "1cake", "cake orders", "../cake", "-cake",
				"a1234567890123456789012345678901234567890" }) {
			assertEquals(Seeding.Status.NAME_NOT_VALID, seeding.seed(work, name, (line) -> {
			}), "Name " + name);
		}
		assertTrue(this.ranIn.isEmpty());
	}

	@Test
	public void alreadyExists(@TempDir Path work) throws Exception {
		Files.createDirectories(work.resolve("cake-orders"));
		assertEquals(Seeding.Status.ALREADY_EXISTS, new Seeding(TEMPLATE, this.unpacking("2.0.0")).seed(work,
				"cake-orders", (line) -> {
				}));
		assertTrue(this.ranIn.isEmpty());
	}

	@Test
	public void unpackFailed(@TempDir Path work) throws Exception {
		Maven failing = (folder, arguments, environment, output) -> {
			output.accept("Could not find artifact");
			return 1;
		};
		assertEquals(Seeding.Status.UNPACK_FAILED, new Seeding(TEMPLATE, failing).seed(work, "cake-orders", (line) -> {
		}));
		assertEquals(List.of(), this.folders(work), "Nothing is left part way");
	}

	@Test
	public void pluginNotMatching(@TempDir Path work) throws Exception {
		assertEquals(Seeding.Status.PLUGIN_NOT_MATCHING, new Seeding(TEMPLATE, this.unpacking("1.9.0")).seed(work,
				"cake-orders", (line) -> {
				}));
		assertEquals(List.of(), this.folders(work), "Nothing is left part way");
	}

	@Test
	public void seedsAgainAfterStoppingPartWay(@TempDir Path work) throws Exception {
		Files.createDirectories(work.resolve(Seeding.SEEDING_PREFIX + "cake-orders/left"));
		assertEquals(Seeding.Status.SEEDED, new Seeding(TEMPLATE, this.unpacking("2.0.0")).seed(work, "cake-orders",
				(line) -> {
				}));
		assertFalse(Files.exists(work.resolve("cake-orders/left")));
	}

	@Test
	public void renames(@TempDir Path work) throws Exception {
		new Seeding(TEMPLATE, this.unpacking("2.0.0")).seed(work, "my-application", (line) -> {
		});
		assertEquals(Seeding.Status.RENAMED, Seeding.rename(work, "my-application", "cake-orders"));
		assertEquals(List.of(work.resolve("cake-orders")), this.folders(work));
		assertEquals("cake-orders", Project.find(work.resolve("cake-orders")).getApplication());
	}

	@Test
	public void renameRefused(@TempDir Path work) throws Exception {
		new Seeding(TEMPLATE, this.unpacking("2.0.0")).seed(work, "my-application", (line) -> {
		});
		Files.createDirectories(work.resolve("taken"));
		assertEquals(Seeding.Status.NAME_NOT_VALID, Seeding.rename(work, "my-application", "Cake Orders"));
		assertEquals(Seeding.Status.NAME_NOT_VALID, Seeding.rename(work, "../my-application", "cake-orders"));
		assertEquals(Seeding.Status.NOT_FOUND, Seeding.rename(work, "missing", "cake-orders"));
		assertEquals(Seeding.Status.ALREADY_EXISTS, Seeding.rename(work, "my-application", "taken"));
		assertEquals(Seeding.Status.FAILED, Seeding.rename(work, "taken", "cake-orders"), "Not an application");
		assertEquals("my-application", Project.find(work.resolve("my-application")).getApplication());
	}

	private List<Path> folders(Path work) throws Exception {
		try (Stream<Path> list = Files.list(work)) {
			return list.sorted().toList();
		}
	}

}
