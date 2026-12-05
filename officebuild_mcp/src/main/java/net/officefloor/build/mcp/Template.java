package net.officefloor.build.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

/**
 * <p>
 * The template new applications start from, at the version the platform names,
 * fixed when OfficeBuild is built. So OfficeAssistant's image always seeds the
 * template its OfficeBuild was released with.
 * <p>
 * The template is one zip, unpacked with one Maven command needing no
 * <code>pom.xml</code>. Locally, <code>mvn -f release/pom.xml install</code>
 * in OfficeTemplate puts it in the local Maven repository, otherwise it comes
 * from Maven Central.
 *
 * @param groupId                 Group of the template.
 * @param artifactId              Artifact of the template.
 * @param version                 Version of the template.
 * @param dependencyPluginVersion Version of Maven's dependency plugin, which
 *                                unpacks it.
 * @param vitePluginVersion       Version of the front end's Vite plugin,
 *                                <code>@officefloor/officecloud-vite</code>,
 *                                which the template must name, and
 *                                OfficeAssistant's image installs.
 * @param playwrightVersion       Version of Playwright, which the template's
 *                                black box tests must name, and
 *                                OfficeAssistant's image installs the browser
 *                                of, so a test never downloads it.
 * @param platformVersion         Version of the platform, and of this
 *                                OfficeBuild, which seeding writes in as the
 *                                application's <code>officebuild-version</code>.
 * @author Daniel Sagenschneider
 */
public record Template(String groupId, String artifactId, String version, String dependencyPluginVersion,
		String vitePluginVersion, String playwrightVersion, String platformVersion) {

	/**
	 * Obtains the template, as OfficeBuild was built with.
	 *
	 * @return {@link Template}.
	 */
	public static Template of() {
		Properties properties = new Properties();
		try (InputStream input = Template.class.getResourceAsStream("template.properties")) {
			if (input == null) {
				throw new IllegalStateException("OfficeBuild was built without the template's coordinates");
			}
			properties.load(input);
		} catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
		Template template = new Template(properties.getProperty("groupId"), properties.getProperty("artifactId"),
				properties.getProperty("version"), properties.getProperty("dependencyPluginVersion"),
				properties.getProperty("vitePluginVersion"), properties.getProperty("playwrightVersion"),
				properties.getProperty("platformVersion"));
		for (String value : List.of(template.groupId, template.artifactId, template.version,
				template.dependencyPluginVersion, template.vitePluginVersion, template.playwrightVersion,
				template.platformVersion)) {
			if ((value == null) || value.isBlank() || value.contains("${")) {
				throw new IllegalStateException("OfficeBuild was built without the template's coordinates");
			}
		}
		return template;
	}

	/**
	 * Obtains the template's artifact, as Maven names it.
	 *
	 * @return Artifact, such as <code>net.officefloor.build:template:1.0.0:zip</code>.
	 */
	public String artifact() {
		return this.groupId + ":" + this.artifactId + ":" + this.version + ":zip";
	}

	/**
	 * Obtains the arguments to Maven that unpack the template into a folder.
	 * Maven is run from any folder, as it needs no project.
	 *
	 * @param folder Folder of the new application.
	 * @return Arguments to Maven.
	 */
	public List<String> unpackArguments(Path folder) {
		return List.of("-B", "org.apache.maven.plugins:maven-dependency-plugin:" + this.dependencyPluginVersion
				+ ":unpack", "-Dartifact=" + this.artifact(), "-DoutputDirectory=" + folder.toAbsolutePath());
	}

}
