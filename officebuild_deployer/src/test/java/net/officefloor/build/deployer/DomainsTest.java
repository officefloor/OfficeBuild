package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;

/**
 * Tests the application's own domain in the person's AWS account.
 *
 * @author Daniel Sagenschneider
 */
public class DomainsTest {

	@RegisterExtension
	@Order(1)
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	/**
	 * Name servers DNS answers for each domain, standing in for DNS.
	 */
	private final Map<String, List<String>> answered = new java.util.HashMap<>();

	private Domains domains() {
		return new Domains(new AwsAccess() {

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
			public AwsCredentialsProvider getCredentials() {
				return emulator.getCredentialsProvider();
			}
		}, (domain) -> this.answered.getOrDefault(domain, List.of()));
	}

	@Test
	public void checksTheName() {
		assertEquals("bloom-shop.com", Domains.check(" Bloom-Shop.COM "));
		for (String wrong : new String[] { "https://bloom-shop.com", "bloom shop", "bloom", "" }) {
			assertThrows(IllegalArgumentException.class, () -> Domains.check(wrong), wrong);
		}
	}

	@Test
	public void looksUpTheNameServersInDns() throws Exception {
		try (java.net.DatagramSocket dns = new java.net.DatagramSocket(0,
				java.net.InetAddress.getLoopbackAddress())) {
			Thread server = new Thread(() -> answerNameServers(dns, "brought.com",
					List.of("ns-1.awsdns-01.org", "ns-2.awsdns-02.co.uk")));
			server.setDaemon(true);
			server.start();
			String address = "dns://127.0.0.1:" + dns.getLocalPort();
			assertEquals(List.of("ns-1.awsdns-01.org.", "ns-2.awsdns-02.co.uk."),
					Domains.lookUpNameServers("brought.com", address).stream().sorted().toList());
			assertEquals(List.of(), Domains.lookUpNameServers("unknown.com", address), "Not answering");

			// Within a Maven plugin, whose class loader has not the JDK's own DNS
			Thread thread = Thread.currentThread();
			ClassLoader loader = thread.getContextClassLoader();
			try (java.net.URLClassLoader plugin = new java.net.URLClassLoader(new java.net.URL[0], null)) {
				thread.setContextClassLoader(plugin);
				assertEquals(2, Domains.lookUpNameServers("brought.com", address).size(), "Within a Maven plugin");
				assertEquals(plugin, thread.getContextClassLoader(), "Should leave the class loader as it was");
			} finally {
				thread.setContextClassLoader(loader);
			}
		}
	}

	/**
	 * Stands in for DNS, answering the name servers of one domain, and that any
	 * other does not exist.
	 */
	private static void answerNameServers(java.net.DatagramSocket dns, String domain, List<String> servers) {
		byte[] buffer = new byte[512];
		while (!dns.isClosed()) {
			try {
				java.net.DatagramPacket query = new java.net.DatagramPacket(buffer, buffer.length);
				dns.receive(query);
				java.nio.ByteBuffer read = java.nio.ByteBuffer.wrap(query.getData(), 0, query.getLength());
				read.position(12);
				StringBuilder asked = new StringBuilder();
				for (int length = read.get(); length > 0; length = read.get()) {
					byte[] label = new byte[length];
					read.get(label);
					asked.append(asked.isEmpty() ? "" : ".").append(new String(label, java.nio.charset.StandardCharsets.US_ASCII));
				}
				read.position(read.position() + 4); // type and class
				int questionEnd = read.position();
				boolean known = asked.toString().equalsIgnoreCase(domain);
				java.io.ByteArrayOutputStream answer = new java.io.ByteArrayOutputStream();
				java.io.DataOutputStream out = new java.io.DataOutputStream(answer);
				out.write(query.getData(), 0, 2); // id
				out.writeShort(known ? 0x8180 : 0x8183); // response, else no such name
				out.writeShort(1);
				out.writeShort(known ? servers.size() : 0);
				out.writeShort(0);
				out.writeShort(0);
				out.write(query.getData(), 12, questionEnd - 12);
				for (String server : known ? servers : List.<String>of()) {
					java.io.ByteArrayOutputStream name = new java.io.ByteArrayOutputStream();
					for (String label : server.split("\\.")) {
						name.write(label.length());
						name.writeBytes(label.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
					}
					name.write(0);
					out.writeShort(0xC00C); // the name asked
					out.writeShort(2); // NS
					out.writeShort(1); // IN
					out.writeInt(300);
					out.writeShort(name.size());
					out.write(name.toByteArray());
				}
				byte[] bytes = answer.toByteArray();
				dns.send(new java.net.DatagramPacket(bytes, bytes.length, query.getSocketAddress()));
			} catch (java.io.IOException ex) {
				return; // closed
			}
		}
	}

	@UsesAwsEmulatorTest
	public void makesTheZoneOfADomainBroughtOnce() {
		String domain = "brought-" + System.nanoTime() + ".com";
		Domains domains = this.domains();
		assertTrue(domains.find(domain).isEmpty(), "None yet");

		// Made for a domain the person brings, with its name servers to set
		Domains.Zone zone = domains.make(domain);
		try {
			assertTrue(zone.id().matches("Z[A-Z0-9]+"), zone.id());
			assertEquals(4, zone.nameServers().size(), zone.nameServers().toString());

			// Found again, and never made twice
			assertEquals(zone, domains.find(domain).orElseThrow());
			assertEquals(zone, domains.make(domain));
			try (Route53Client route53 = emulator.client(Route53Client.builder())) {
				List<String> named = new ArrayList<>();
				route53.listHostedZones().hostedZones().forEach((each) -> named.add(each.name()));
				assertEquals(1, named.stream().filter((name) -> name.equals(domain + ".")).count(), named.toString());
			}

			// Waits until the domain answers from them, as set where it was bought
			assertFalse(domains.isDelegated(domain, zone), "Not answering");
			this.answered.put(domain, List.of(zone.nameServers().get(0)));
			assertFalse(domains.isDelegated(domain, zone), "Only some set");
			List<String> set = new ArrayList<>();
			zone.nameServers().forEach((server) -> set.add(server.toUpperCase() + "."));
			this.answered.put(domain, set);
			assertTrue(domains.isDelegated(domain, zone), "All set, as DNS gives them");
		} finally {
			try (Route53Client route53 = emulator.client(Route53Client.builder())) {
				route53.deleteHostedZone((request) -> request.id(zone.id()));
			}
		}
	}

}
