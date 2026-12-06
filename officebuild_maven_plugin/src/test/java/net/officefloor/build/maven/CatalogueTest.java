package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.build.maven.Catalogue.Bom;
import net.officefloor.build.maven.Catalogue.Coordinates;
import net.officefloor.build.maven.Catalogue.Used;

/**
 * Tests the {@link Catalogue}.
 *
 * @author Daniel Sagenschneider
 */
public class CatalogueTest {

	private static final Coordinates PLATFORM = new Coordinates("net.officefloor.build", "platform", "1.0.0");

	private static final Coordinates CLOUD = new Coordinates("net.officefloor.cloud", "bom", "1.0.0");

	private static final Coordinates LIBRARY = new Coordinates("software.amazon.awssdk", "bom", "2.0.0");

	private static final Coordinates OTHERS = new Coordinates("com.example", "bom", "3.0.0");

	private static final Coordinates HOSTING = new Coordinates("net.officefloor.cloud", "officecloud_lambda",
			"1.0.0");

	private static final Coordinates SIGN_IN = new Coordinates("net.officefloor.cloud",
			"officecloud_authentication", "1.0.0");

	private static final Coordinates STORE = new Coordinates("net.officefloor.cloud", "officecloud_dynamodb",
			"1.0.0");

	private static final Coordinates MODEL = new Coordinates("net.officefloor.cloud", "officecloud_cloudformation",
			"1.0.0");

	private static final Coordinates SDK = new Coordinates("software.amazon.awssdk", "s3", "2.0.0");

	private static final Coordinates BOOKING = new Coordinates("com.example", "booking", "3.0.0");

	/**
	 * {@link Catalogue.Repository} of BOMs and jars made in the test.
	 */
	private static class StandIn implements Catalogue.Repository {

		private final Map<String, Bom> boms = new HashMap<>();

		private final Map<String, Path> jars = new HashMap<>();

		private final List<String> read = new ArrayList<>();

		private StandIn(Path folder) throws Exception {
			this.bom(PLATFORM, false, List.of(CLOUD));
			this.bom(CLOUD, true, List.of(LIBRARY), HOSTING, SIGN_IN, STORE, MODEL);
			this.bom(LIBRARY, false, List.of(), SDK);
			this.bom(OTHERS, true, List.of(), BOOKING);
			this.jar(folder, HOSTING, "hosting");
			this.jar(folder, SIGN_IN, "authentication");
			this.jar(folder, STORE, "key-value-store");
			this.jar(folder, MODEL, null);
			this.jar(folder, BOOKING, "booking");
		}

		private void bom(Coordinates coordinates, boolean listsComponents, List<Coordinates> imports,
				Coordinates... managed) {
			this.boms.put(coordinates.toString(), new Bom(coordinates, listsComponents, imports, List.of(managed)));
		}

		private void jar(Path folder, Coordinates coordinates, String name) throws Exception {
			Path jar = folder.resolve(coordinates.artifactId() + ".jar");
			try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
				if (name != null) {
					write(zip, Catalogue.DESCRIPTION_ENTRY, "{\"name\":\"" + name + "\",\"summary\":\"Does " + name
							+ "\",\"useWhen\":\"Needs " + name + "\",\"services\":[{\"service\":\"AWS Lambda\","
							+ "\"resources\":[\"AWS::Lambda::Function\"]}],\"configuration\":[],\"guide\":\"description.md\"}");
					write(zip, "META-INF/officecloud/description.md", "# Guide of " + name);
				}
				write(zip, "Code.class", "code");
			}
			this.jars.put(coordinates.toString(), jar);
		}

		private static void write(ZipOutputStream zip, String entry, String content) throws Exception {
			zip.putNextEntry(new ZipEntry(entry));
			OutputStream output = zip;
			output.write(content.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}

		@Override
		public Bom bom(Coordinates coordinates) {
			return this.boms.get(coordinates.toString());
		}

		@Override
		public Path jar(Coordinates coordinates) {
			this.read.add(coordinates.artifactId());
			return this.jars.get(coordinates.toString());
		}
	}

	@Test
	public void listsComponentsOfBomsThatDescribeThem(@TempDir Path folder) throws Exception {
		StandIn repository = new StandIn(folder);
		Catalogue catalogue = Catalogue.gather(List.of(PLATFORM), repository, null);
		assertEquals(List.of("hosting", "authentication", "key-value-store"), catalogue.getNames());
		assertEquals(List.of(PLATFORM.toString(), CLOUD.toString(), LIBRARY.toString()), catalogue.getBoms());
		assertFalse(repository.read.contains("s3"), "Never downloads a library's jars");
		assertTrue(repository.read.contains("officecloud_cloudformation"), "Jar without a description is skipped");

		Map<String, Object> hosting = catalogue.list(null).get(0);
		assertEquals("Does hosting", hosting.get("summary"));
		assertEquals("Needs hosting", hosting.get("useWhen"));
		assertEquals(List.of("AWS Lambda"), hosting.get("services"));
		assertEquals(true, hosting.get("fromPlatform"));
		assertFalse(hosting.containsKey("used"), "No application to use it yet");
		assertFalse(hosting.containsKey("guide"), "Listing keeps the AI's context small");
	}

	@Test
	public void marksWhatIsUsed(@TempDir Path folder) throws Exception {
		Catalogue catalogue = Catalogue.gather(List.of(PLATFORM), new StandIn(folder), null);
		List<Map<String, Object>> list = catalogue.list(List.of(new Used(HOSTING.key(), null),
				new Used(SIGN_IN.key(), null), new Used(STORE.key(), SIGN_IN.key())));
		assertEquals("direct", list.get(0).get("used"));
		assertEquals("direct", list.get(1).get("used"));
		assertEquals("through", list.get(2).get("used"));
		assertEquals("authentication", list.get(2).get("through"), "Named by its component");

		List<Map<String, Object>> unused = catalogue.list(List.of(new Used(HOSTING.key(), null)));
		assertEquals("no", unused.get(1).get("used"));
	}

	@Test
	public void describesOneInFull(@TempDir Path folder) throws Exception {
		Catalogue catalogue = Catalogue.gather(List.of(PLATFORM), new StandIn(folder), null);
		Map<String, Object> signIn = catalogue.describe("authentication", List.of());
		assertEquals("# Guide of authentication", signIn.get("guide"), "Guide read from the jar");
		assertEquals("officecloud_authentication", signIn.get("artifactId"));
		assertEquals("no", signIn.get("used"));
		assertNull(catalogue.describe("unknown", null));
	}

	@Test
	public void othersNotFromPlatform(@TempDir Path folder) throws Exception {
		Catalogue catalogue = Catalogue.gather(List.of(PLATFORM, OTHERS), new StandIn(folder), null);
		Map<String, Object> booking = catalogue.describe("booking", null);
		assertEquals(false, booking.get("fromPlatform"));
		assertEquals(OTHERS.toString(), booking.get("bom"));
	}

	@Test
	public void keptUntilBomsChange(@TempDir Path folder) throws Exception {
		Path kept = folder.resolve("target/officebuild/catalogue.json");
		StandIn repository = new StandIn(folder);
		Catalogue.gather(List.of(PLATFORM), repository, kept);
		assertTrue(Files.isRegularFile(kept));
		repository.read.clear();

		// Same BOMs, so jars not read again
		Catalogue again = Catalogue.gather(List.of(PLATFORM), repository, kept);
		assertEquals(List.of(), repository.read);
		assertEquals("# Guide of hosting", again.describe("hosting", null).get("guide"));

		// Another BOM, so gathered again
		Catalogue more = Catalogue.gather(List.of(PLATFORM, OTHERS), repository, kept);
		assertFalse(repository.read.isEmpty());
		assertTrue(more.getNames().contains("booking"));
	}

	@Test
	public void snapshotsAlwaysGatheredAgain(@TempDir Path folder) throws Exception {
		Coordinates snapshot = new Coordinates("net.officefloor.build", "platform", "1.0.0-SNAPSHOT");
		StandIn repository = new StandIn(folder);
		repository.bom(snapshot, false, List.of(CLOUD));
		Path kept = folder.resolve("catalogue.json");
		Catalogue.gather(List.of(snapshot), repository, kept);
		repository.read.clear();
		Catalogue.gather(List.of(snapshot), repository, kept);
		assertFalse(repository.read.isEmpty(), "Built locally with mvn install, so may have changed");
	}

	@Test
	public void twoComponentsOfOneName(@TempDir Path folder) throws Exception {
		StandIn repository = new StandIn(folder);
		repository.jar(folder, BOOKING, "hosting");
		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> Catalogue.gather(List.of(PLATFORM, OTHERS), repository, null));
		assertTrue(failure.getMessage().contains("Two components are named hosting"), failure.getMessage());
	}

	@Test
	public void addsDependencyKeepingTheRest() throws Exception {
		String pom = """
				<?xml version="1.0" encoding="UTF-8"?>
				<project>
					<modelVersion>4.0.0</modelVersion>
					<artifactId>app</artifactId>
					<dependencies>
						<!-- Hosting -->
						<dependency>
							<groupId>net.officefloor.cloud</groupId>
							<artifactId>officecloud_lambda</artifactId>
						</dependency>
					</dependencies>
					<build>
						<plugins>
							<plugin>
								<artifactId>example</artifactId>
								<dependencies>
								</dependencies>
							</plugin>
						</plugins>
					</build>
				</project>
				""";
		String added = AddMojo.add(pom, "net.officefloor.cloud", "officecloud_storage");
		assertEquals(pom.replace("""
						</dependency>
					</dependencies>
				""", """
						</dependency>
						<dependency>
							<groupId>net.officefloor.cloud</groupId>
							<artifactId>officecloud_storage</artifactId>
						</dependency>
					</dependencies>
				"""), added);
		assertNull(AddMojo.add(added, "net.officefloor.cloud", "officecloud_storage"), "Already added");
	}

	@Test
	public void addsDependenciesWhenNone() throws Exception {
		String pom = "<project>\n  <modelVersion>4.0.0</modelVersion>\n  <artifactId>app</artifactId>\n  <build>\n  </build>\n</project>\n";
		assertEquals("<project>\n  <modelVersion>4.0.0</modelVersion>\n  <artifactId>app</artifactId>\n"
				+ "  <dependencies>\n    <dependency>\n      <groupId>g</groupId>\n      <artifactId>a</artifactId>\n"
				+ "    </dependency>\n  </dependencies>\n  <build>\n  </build>\n</project>\n",
				AddMojo.add(pom, "g", "a"));
	}

}
