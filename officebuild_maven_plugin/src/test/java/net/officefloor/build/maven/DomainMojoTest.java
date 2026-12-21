package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Domains;
import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import tools.jackson.databind.ObjectMapper;

/**
 * Tests the <code>domain</code> goal, choosing the domain the application is
 * published at.
 *
 * @author Daniel Sagenschneider
 */
public class DomainMojoTest {

	@RegisterExtension
	@Order(1)
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	private final List<String> infos = new ArrayList<>();

	/**
	 * Name servers DNS answers for each domain, standing in for DNS.
	 */
	private final Map<String, List<String>> answered = new HashMap<>();

	private String run(Path base, String domain, boolean bring) throws Exception {
		DomainMojo mojo = new DomainMojo();
		mojo.domain = domain;
		mojo.bring = bring;
		mojo.resourcesDirectory = base.resolve("src/main/resources").toFile();
		String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		mojo.classpathElements = Arrays.asList(classPath.split(File.pathSeparator));
		mojo.used = List.of();
		mojo.pomFile = base.resolve("pom.xml");
		mojo.baseDirectory = base.toFile();
		mojo.environment = "production";
		mojo.components = List.of(new File("."));
		mojo.application = "goal-domain";
		mojo.region = "us-east-1";
		AwsAccess access = emulatorAccess();
		mojo.access = access;
		mojo.domains = new Domains(access, (name) -> this.answered.getOrDefault(name, List.of()));
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				infos.add(content.toString());
			}
		});
		mojo.execute();
		return (String) this.answer().get("status");
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> answer() {
		String line = this.infos.stream().filter((info) -> info.startsWith(AbstractComponentMojo.ANSWER_LINE))
				.reduce((first, last) -> last).orElseThrow();
		return new ObjectMapper().readValue(line.substring(AbstractComponentMojo.ANSWER_LINE.length()), Map.class);
	}

	private static Path settings(Path base) {
		return base.resolve("src/main/resources").resolve(DomainMojo.SETTINGS_FILE);
	}

	@Test
	public void keepsTheAddressCloudFrontGives(@TempDir Path base) throws Exception {
		assertEquals(DomainMojo.NOT_CHOSEN, this.run(base, null, false));
		assertEquals(DomainMojo.NOT_VALID, this.run(base, "https://bloom-shop.com/", false));
		assertFalse(Files.exists(settings(base)), "Nothing kept");

		// Chosen, so kept as the domain left blank
		assertEquals(DomainMojo.CLOUDFRONT, this.run(base, DomainMojo.NONE, false));
		assertEquals("domain=\n", Files.readString(settings(base)));
		assertEquals(DomainMojo.CLOUDFRONT, this.run(base, null, false));
	}

	@UsesAwsEmulatorTest
	public void boughtThroughRoute53(@TempDir Path base) throws Exception {
		String domain = "bought-" + System.nanoTime() + ".com";

		// Not bought yet, so the person buys it in the AWS window
		assertEquals(DomainMojo.NOT_BOUGHT, this.run(base, domain, false));
		assertFalse(Files.exists(settings(base)), "Nothing kept");

		// Bought, its hosted zone made with it
		String zone;
		try (Route53Client route53 = emulator.client(Route53Client.builder())) {
			zone = route53.createHostedZone((request) -> request.name(domain).callerReference("bought-" + domain))
					.hostedZone().id().replaceFirst("^/hostedzone/", "");
		}
		try {
			assertEquals(DomainMojo.READY, this.run(base, domain.toUpperCase(), false));
			assertEquals("https://" + domain, this.answer().get("address"));
			assertEquals("domain.zone=" + zone + "\ndomain=" + domain + "\n", Files.readString(settings(base)));

			// Kept with the code, so answered asking AWS nothing
			assertEquals(DomainMojo.READY, this.run(base, null, false));
			assertEquals(domain, this.answer().get("domain"));

			// Back to the address CloudFront gives
			assertEquals(DomainMojo.CLOUDFRONT, this.run(base, DomainMojo.NONE, false));
			assertEquals("domain=\n", Files.readString(settings(base)));
		} finally {
			try (Route53Client route53 = emulator.client(Route53Client.builder())) {
				route53.deleteHostedZone((request) -> request.id(zone));
			}
		}
	}

	@UsesAwsEmulatorTest
	@SuppressWarnings("unchecked")
	public void broughtFromElsewhere(@TempDir Path base) throws Exception {
		String domain = "brought-" + System.nanoTime() + ".com";

		// Given a hosted zone, its name servers to set where it was bought
		assertEquals(DomainMojo.NAME_SERVERS, this.run(base, domain, true));
		List<String> servers = (List<String>) this.answer().get("nameServers");
		try {
			assertEquals(4, servers.size(), servers.toString());
			assertFalse(Files.exists(settings(base)), "Not kept until it answers from them");

			// Asked again, the same name servers, until it answers from them
			assertEquals(DomainMojo.NAME_SERVERS, this.run(base, domain, true));
			assertEquals(servers, this.answer().get("nameServers"));
			this.answered.put(domain, servers);
			assertEquals(DomainMojo.READY, this.run(base, domain, true));
			assertTrue(Files.readString(settings(base)).endsWith("\ndomain=" + domain + "\n"));
		} finally {
			try (Route53Client route53 = emulator.client(Route53Client.builder())) {
				route53.listHostedZonesByName((request) -> request.dnsName(domain + ".")).hostedZones().stream()
						.filter((zone) -> zone.name().equals(domain + "."))
						.forEach((zone) -> route53.deleteHostedZone((request) -> request.id(zone.id())));
			}
		}
	}

	private static AwsAccess emulatorAccess() {
		return new AwsAccess() {

			@Override
			public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder,
					Region region) {
				return emulator.configure(builder);
			}

			@Override
			public Optional<URI> getEndpoint() {
				return Optional.of(emulator.getEndpoint());
			}

			@Override
			public software.amazon.awssdk.auth.credentials.AwsCredentialsProvider getCredentials() {
				return emulator.getCredentialsProvider();
			}
		};
	}

}
