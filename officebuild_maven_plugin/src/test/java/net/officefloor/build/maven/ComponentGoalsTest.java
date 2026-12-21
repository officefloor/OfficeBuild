package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;

/**
 * Tests the goals running a component's plug in: install, needs, setting,
 * values and remove.
 *
 * @author Daniel Sagenschneider
 */
public class ComponentGoalsTest {

	private static final String POM = """
			<project>
				<modelVersion>4.0.0</modelVersion>
				<groupId>app</groupId>
				<artifactId>app</artifactId>
				<dependencyManagement>
					<dependencies>
						<dependency>
							<groupId>net.officefloor.test</groupId>
							<artifactId>testcloud_provider</artifactId>
							<version>1</version>
						</dependency>
					</dependencies>
				</dependencyManagement>
				<dependencies>
					<dependency>
						<groupId>net.officefloor.web</groupId>
						<artifactId>woof</artifactId>
					</dependency>
					<dependency>
						<groupId>net.officefloor.test</groupId>
						<artifactId>testcloud_provider</artifactId>
					</dependency>
				</dependencies>
			</project>
			""";

	private static ComponentPlugIns.Used base(String through) {
		return new ComponentPlugIns.Used("base", "net.officefloor.test", "testcloud_base", through,
				Map.of("name", "base", "installer", "net.officefloor.build.maven.plugin.BaseInstaller"));
	}

	private static ComponentPlugIns.Used provider() {
		return new ComponentPlugIns.Used("provider", "net.officefloor.test", "testcloud_provider", null,
				Map.of("name", "provider", "installer", "net.officefloor.build.maven.plugin.ProviderInstaller",
						"requires", List.of("base"), "kind", "sign-in"));
	}

	private static final List<ComponentPlugIns.Used> USED = List.of(base("net.officefloor.test:testcloud_provider"),
			provider(), new ComponentPlugIns.Used("plain", "net.officefloor.test", "testcloud_plain", null,
					Map.of("name", "plain")));

	private final List<String> infos = new ArrayList<>();

	private <M extends AbstractComponentMojo> M mojo(M mojo, String name, Path app) throws Exception {
		mojo.name = name;
		mojo.resourcesDirectory = app.resolve("src/main/resources").toFile();
		String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		mojo.classpathElements = Arrays.asList(classPath.split(File.pathSeparator));
		mojo.used = USED;
		mojo.pomFile = app.resolve("pom.xml");
		if (!Files.exists(mojo.pomFile)) {
			Files.writeString(mojo.pomFile, POM);
		}
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		return mojo;
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> answer() {
		String line = this.infos.stream().filter((info) -> info.startsWith(AbstractComponentMojo.ANSWER_LINE))
				.reduce((first, last) -> last).orElseThrow();
		return new ObjectMapper().readValue(line.substring(AbstractComponentMojo.ANSWER_LINE.length()), Map.class);
	}

	private static String settings(Path app, String file) throws Exception {
		Path path = app.resolve("src/main/resources").resolve(file);
		return Files.exists(path) ? Files.readString(path) : null;
	}

	@Test
	@SuppressWarnings("unchecked")
	public void installsWhatItRequiresFirst(@TempDir Path app) throws Exception {
		mojo(new InstallMojo(), "provider", app).execute();
		Map<String, Object> answer = this.answer();
		assertEquals(InstallMojo.INSTALLED, answer.get("status"));
		assertEquals(List.of("base", "provider"), answer.get("installed"));
		assertEquals(List.of("testcloud/base.properties", "testcloud/provider.properties"), answer.get("settings"));
		assertEquals("callback=/api/callback\n", settings(app, "testcloud/base.properties"), "Each in its own file");
		assertEquals("scopes=email\n", settings(app, "testcloud/provider.properties"));

		// Needs of each, settings missing, secrets checked once connected
		List<Map<String, Object>> needs = (List<Map<String, Object>>) answer.get("needs");
		assertEquals(List.of("base:issuer:missing", "provider:domain:missing", "provider:client-secret:in_aws"),
				needs.stream().map((need) -> need.get("component") + ":" + need.get("id") + ":" + need.get("state"))
						.toList());

		// Again keeps what is set
		Files.writeString(app.resolve("src/main/resources/testcloud/base.properties"), "callback=/auth\n");
		mojo(new InstallMojo(), "provider", app).execute();
		assertEquals("callback=/auth\n", settings(app, "testcloud/base.properties"));
	}

	@Test
	public void notAdded(@TempDir Path app) throws Exception {
		assertThrows(MojoFailureException.class, () -> mojo(new InstallMojo(), "missing", app).execute());
		assertEquals(AbstractComponentMojo.NOT_ADDED, this.answer().get("status"));
	}

	@Test
	public void withoutInstaller(@TempDir Path app) throws Exception {
		mojo(new InstallMojo(), "plain", app).execute();
		assertEquals(List.of("plain"), this.answer().get("installed"));
		assertFalse(Files.exists(app.resolve("src/main/resources")), "Nothing to keep");
	}

	@Test
	@SuppressWarnings("unchecked")
	public void givesSetting(@TempDir Path app) throws Exception {
		SettingMojo setting = mojo(new SettingMojo(), "provider", app);
		setting.need = "domain";
		setting.value = "my-shop";
		setting.execute();
		assertEquals(SettingMojo.SAVED, this.answer().get("status"));
		assertEquals("domain=my-shop\n", settings(app, "testcloud/base.properties"), "In the file of the base reading it");

		mojo(new NeedsMojo(), "provider", app).execute();
		List<Map<String, Object>> needs = (List<Map<String, Object>>) this.answer().get("needs");
		assertEquals("given", needs.get(1).get("state"));

		setting = mojo(new SettingMojo(), "provider", app);
		setting.need = "domain";
		setting.value = "My Shop";
		setting.execute();
		assertEquals(SettingMojo.NOT_VALID, this.answer().get("status"));
		assertEquals("[a-z-]+", this.answer().get("pattern"));

		setting = mojo(new SettingMojo(), "provider", app);
		setting.need = "client-secret";
		setting.value = "never-here";
		setting.execute();
		assertEquals(SettingMojo.NOT_SETTING, this.answer().get("status"), "A secret goes straight to AWS");
		assertFalse(settings(app, "testcloud/base.properties").contains("never-here"));
		assertFalse(String.join("\n", this.infos).contains("never-here"), "Never shown");
	}

	@Test
	@SuppressWarnings("unchecked")
	public void values(@TempDir Path app) throws Exception {
		ValuesMojo values = mojo(new ValuesMojo(), "provider", app);
		values.execute();
		assertEquals(ValuesMojo.NO_REGION, this.answer().get("status"));

		Files.createDirectories(app.resolve("src/main/resources/testcloud"));
		Files.writeString(app.resolve("src/main/resources/testcloud/base.properties"), "domain=my-shop\n");
		values = mojo(new ValuesMojo(), "provider", app);
		values.region = "ap-southeast-2";
		values.address = "https://shop.example.com";
		values.execute();
		List<Map<String, Object>> given = (List<Map<String, Object>>) this.answer().get("values");
		assertEquals("https://my-shop.auth.ap-southeast-2.example.com", given.get(0).get("value"));
		assertEquals("https://shop.example.com", given.get(1).get("value"));

		// AWS's own address chosen, so the address once live
		Files.createDirectories(app.resolve("src/main/resources/officecloud"));
		Files.writeString(app.resolve("src/main/resources/officecloud/lambda.properties"), "domain=\n");
		values = mojo(new ValuesMojo(), "provider", app);
		values.region = "ap-southeast-2";
		values.address = "https://shop.example.com";
		values.execute();
		given = (List<Map<String, Object>>) this.answer().get("values");
		assertEquals("https://shop.example.com", given.get(1).get("value"));

		// Its own domain, known before it is first live, and where it is found
		Files.writeString(app.resolve("src/main/resources/officecloud/lambda.properties"),
				"domain=bloom-shop.com\ndomain.zone=Z0123\n");
		values = mojo(new ValuesMojo(), "provider", app);
		values.region = "ap-southeast-2";
		values.execute();
		given = (List<Map<String, Object>>) this.answer().get("values");
		assertEquals("https://bloom-shop.com", given.get(1).get("value"));
	}

	@Test
	public void removesWithWhatOnlyItBrought(@TempDir Path app) throws Exception {
		mojo(new InstallMojo(), "provider", app).execute();
		Files.writeString(app.resolve("src/main/resources/testcloud/base.properties"),
				"callback=/api/callback\ndomain=my-shop\n");
		Files.writeString(app.resolve("src/main/resources/testcloud/other.properties"), "kept=true\n");

		// The base is required by the plug in
		mojo(new RemoveMojo(), "base", app).execute();
		assertEquals(RemoveMojo.REQUIRED_BY, this.answer().get("status"));
		assertEquals(List.of("provider"), this.answer().get("by"));

		// Removing the plug in removes the base it brought
		mojo(new RemoveMojo(), "provider", app).execute();
		Map<String, Object> answer = this.answer();
		assertEquals(RemoveMojo.REMOVED, answer.get("status"));
		assertEquals(List.of("provider", "base"), answer.get("removed"));
		assertNull(settings(app, "testcloud/provider.properties"));
		assertNull(settings(app, "testcloud/base.properties"));
		assertEquals("kept=true\n", settings(app, "testcloud/other.properties"), "Others' files kept");
		String pom = Files.readString(app.resolve("pom.xml"));
		assertEquals(POM.replace("\n\t\t<dependency>\n\t\t\t<groupId>net.officefloor.test</groupId>\n\t\t\t<artifactId>testcloud_provider</artifactId>\n\t\t</dependency>", ""),
				pom, "Only its dependency taken out");
		assertTrue(pom.contains("<version>1</version>"), "Its management kept");
	}

	@Test
	public void keepsBaseNamedByPom(@TempDir Path app) throws Exception {
		AbstractComponentMojo remove = mojo(new RemoveMojo(), "provider", app);
		remove.used = List.of(base(null), provider());
		remove.execute();
		assertEquals(List.of("provider"), this.answer().get("removed"), "The pom.xml names the base itself");
	}

	@Test
	public void removeFromPom() throws Exception {
		assertNull(RemoveMojo.remove(POM, "net.officefloor.test", "missing"));
		String removed = RemoveMojo.remove(POM, "net.officefloor.web", "woof");
		assertFalse(removed.contains("<artifactId>woof</artifactId>"), removed);
		assertTrue(removed.contains("<artifactId>testcloud_provider</artifactId>\n\t\t</dependency>\n\t</dependencies>"),
				removed);
	}

}
