package net.officefloor.build.maven;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Domains;

/**
 * <p>
 * Chooses the domain the application is published at, asked at its first
 * release once the person is signed in to AWS, before any plug in is set up,
 * as a plug in such as Google's sign in names the address.
 * <p>
 * The domain is kept with the code, in the hosting's settings,
 * <code>officecloud/lambda.properties</code>, with its Route 53 hosted zone.
 * <ul>
 * <li>A domain bought through Route 53 has its hosted zone, so it is found and
 * kept, answering <code>ready</code>. Not bought yet, it answers
 * <code>not_bought</code>, so the person buys it in the AWS window.</li>
 * <li>A domain the person brings, <code>-Dofficebuild.bring=true</code>, is
 * given a hosted zone. It answers <code>name_servers</code>, listing them for
 * the person to set where they bought it, until the domain answers from them,
 * then <code>ready</code>.</li>
 * <li><code>-Dofficebuild.domain=none</code> keeps the address CloudFront
 * gives, answering <code>cloudfront</code>. It is kept as the domain left
 * blank, so every computer of the team knows it was chosen.</li>
 * <li>No domain given answers the one kept, <code>ready</code> or
 * <code>cloudfront</code>, or <code>not_chosen</code> when none was ever
 * chosen, asking AWS nothing.</li>
 * </ul>
 * Answers <code>not_valid</code> for a name that is not a domain, or
 * <code>not_connected</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "domain", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class DomainMojo extends AbstractAwsComponentMojo {

	public static final String READY = "ready";

	public static final String NOT_BOUGHT = "not_bought";

	public static final String NAME_SERVERS = "name_servers";

	public static final String CLOUDFRONT = "cloudfront";

	public static final String NOT_VALID = "not_valid";

	public static final String NOT_CHOSEN = "not_chosen";

	/**
	 * Value of {@link #domain} keeping the address CloudFront gives.
	 */
	public static final String NONE = "none";

	/**
	 * The hosting's settings file, in <code>src/main/resources</code>.
	 */
	public static final String SETTINGS_FILE = "officecloud/lambda.properties";

	/**
	 * Settings of {@link #SETTINGS_FILE}, as the hosting reads them.
	 */
	public static final String DOMAIN_SETTING = "domain";

	public static final String HOSTED_ZONE_SETTING = "domain.zone";

	/**
	 * Domain to publish at, or {@link #NONE}.
	 */
	@Parameter(property = "officebuild.domain")
	String domain;

	/**
	 * Whether the person brings the domain, bought elsewhere.
	 */
	@Parameter(property = "officebuild.bring", defaultValue = "false")
	boolean bring;

	/**
	 * DNS server to ask for the name servers a domain answers from, such as
	 * <code>dns://127.0.0.1:5353</code> for a stand in. The computer's own when
	 * not given.
	 */
	@Parameter(property = "officebuild.dnsServer")
	String dnsServer;

	/**
	 * {@link Domains}, given by a test to stand in for DNS.
	 */
	Domains domains;

	@Override
	protected boolean isNameRequired() {
		return false;
	}

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		Path file = this.resourcesDirectory.toPath().resolve(SETTINGS_FILE);
		Properties settings = read(file);
		String given = (this.domain == null) ? "" : this.domain.trim();

		// The one kept
		if (given.isEmpty()) {
			String kept = settings.getProperty(DOMAIN_SETTING);
			if (kept == null) {
				return NOT_CHOSEN;
			} else if (kept.isBlank()) {
				return CLOUDFRONT;
			}
			answer.put("domain", kept);
			answer.put("address", "https://" + kept);
			return READY;
		}

		// The address CloudFront gives
		if (NONE.equalsIgnoreCase(given)) {
			settings.setProperty(DOMAIN_SETTING, "");
			settings.remove(HOSTED_ZONE_SETTING);
			write(file, settings);
			return CLOUDFRONT;
		}

		// The person's own domain
		String name;
		try {
			name = Domains.check(given);
		} catch (IllegalArgumentException ex) {
			answer.put("message", "Give a domain such as bloom-shop.com, without https:// or a path");
			return NOT_VALID;
		}
		answer.put("domain", name);
		AwsAccess access = (this.domains != null) ? null : this.access();
		Domains domains = (this.domains != null) ? this.domains
				: new Domains(access, (lookUp) -> Domains.lookUpNameServers(lookUp, this.dnsServer));
		Domains.Zone zone;
		if (this.bring) {
			zone = domains.make(name);
			if (!domains.isDelegated(name, zone)) {
				answer.put("nameServers", zone.nameServers());
				return NAME_SERVERS;
			}
		} else {
			Optional<Domains.Zone> found = domains.find(name);
			if (found.isEmpty()) {
				return NOT_BOUGHT;
			}
			zone = found.get();
		}
		settings.setProperty(DOMAIN_SETTING, name);
		settings.setProperty(HOSTED_ZONE_SETTING, zone.id());
		write(file, settings);
		answer.put("address", "https://" + name);
		answer.put("settings", List.of(SETTINGS_FILE));
		return READY;
	}

	/**
	 * Obtains the address of the domain kept for the application.
	 *
	 * @param resources The application's <code>src/main/resources</code>.
	 * @return Address, such as <code>https://bloom-shop.com</code>, if a domain
	 *         is kept.
	 * @throws IOException If fails to read the settings.
	 */
	static Optional<String> address(Path resources) throws IOException {
		String kept = read(resources.resolve(SETTINGS_FILE)).getProperty(DOMAIN_SETTING, "").trim();
		return kept.isEmpty() ? Optional.empty() : Optional.of("https://" + kept);
	}

	private static Properties read(Path file) throws IOException {
		Properties settings = new Properties();
		if (Files.exists(file)) {
			try (InputStream input = Files.newInputStream(file)) {
				settings.load(input);
			}
		}
		return settings;
	}

	/**
	 * Writes the settings as {@link ComponentPlugIns} does, in the same order
	 * each time, deleting the file left empty.
	 */
	private static void write(Path file, Properties settings) throws IOException {
		if (settings.isEmpty()) {
			Files.deleteIfExists(file);
			return;
		}
		StringWriter written = new StringWriter();
		settings.store(written, null);
		List<String> lines = new ArrayList<>(written.toString().lines().filter((line) -> !line.startsWith("#")).toList());
		lines.sort(null);
		StringBuilder content = new StringBuilder();
		for (String line : lines) {
			content.append(line).append('\n');
		}
		Files.createDirectories(file.getParent());
		Path writing = file.resolveSibling(file.getFileName() + ".writing");
		Files.writeString(writing, content, StandardCharsets.UTF_8);
		Files.move(writing, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
	}

}
