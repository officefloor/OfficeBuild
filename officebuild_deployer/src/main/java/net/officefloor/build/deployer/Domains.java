package net.officefloor.build.deployer;

import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.InitialDirContext;

import net.officefloor.cloud.cloudformation.FrontDoor;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.HostedZone;

/**
 * <p>
 * The application's own domain, in the person's AWS account: its Route 53
 * hosted zone, which keeps its records.
 * <p>
 * A domain bought through Route 53 has its hosted zone made with it, so it is
 * found. A domain the person brings is given a hosted zone, whose name servers
 * they set where they bought it. Until the domain answers from them, its
 * certificate can not be checked, so going live waits.
 *
 * @author Daniel Sagenschneider
 */
public class Domains {

	/**
	 * A hosted zone of a domain.
	 *
	 * @param id          Id, such as <code>Z0123456789ABCDEFGHIJ</code>.
	 * @param nameServers Name servers it answers from.
	 */
	public static record Zone(String id, List<String> nameServers) {
	}

	/**
	 * Route 53 is global, its calls going to <code>us-east-1</code>.
	 */
	private static final Region ROUTE_53_REGION = Region.US_EAST_1;

	private final AwsAccess access;

	private final Function<String, List<String>> nameServersOf;

	/**
	 * Instantiate, looking up the name servers a domain answers from in DNS.
	 *
	 * @param access {@link AwsAccess}.
	 */
	public Domains(AwsAccess access) {
		this(access, (domain) -> lookUpNameServers(domain, null));
	}

	/**
	 * Instantiate.
	 *
	 * @param access        {@link AwsAccess}.
	 * @param nameServersOf Obtains the name servers a domain answers from, such
	 *                      as from DNS, or none when it does not answer.
	 */
	public Domains(AwsAccess access, Function<String, List<String>> nameServersOf) {
		this.access = access;
		this.nameServersOf = nameServersOf;
	}

	/**
	 * Checks a domain name, as the hosting takes it.
	 *
	 * @param domain Domain, such as <code>bloom-shop.com</code>.
	 * @return Domain in lower case.
	 * @throws IllegalArgumentException If not a domain name.
	 */
	public static String check(String domain) throws IllegalArgumentException {
		// The hosting's own check, with a zone that is valid only in form
		FrontDoor.Domain checked = FrontDoor.Domain.parse(domain, "ZCHECK");
		if (checked == null) {
			throw new IllegalArgumentException("Give a domain name, such as bloom-shop.com");
		}
		return checked.name();
	}

	/**
	 * Finds the hosted zone of a domain, such as one made as it was bought
	 * through Route 53.
	 *
	 * @param domain Domain.
	 * @return {@link Zone}, if the account has one.
	 */
	public Optional<Zone> find(String domain) {
		String name = check(domain) + ".";
		try (Route53Client route53 = this.route53()) {
			for (HostedZone zone : route53.listHostedZonesByName((request) -> request.dnsName(name)).hostedZones()) {
				if (zone.name().equalsIgnoreCase(name) && !zone.config().privateZone()) {
					return Optional.of(this.zone(route53, zone.id()));
				}
			}
			return Optional.empty();
		}
	}

	/**
	 * Obtains the hosted zone of a domain the person brings, making it when the
	 * account has none.
	 *
	 * @param domain Domain.
	 * @return {@link Zone}.
	 */
	public Zone make(String domain) {
		Optional<Zone> found = this.find(domain);
		if (found.isPresent()) {
			return found.get();
		}
		String name = check(domain);
		try (Route53Client route53 = this.route53()) {
			String id = route53.createHostedZone((request) -> request.name(name)
					.callerReference("officebuild-" + UUID.randomUUID())
					.hostedZoneConfig((config) -> config.comment("The application's own domain, made by OfficeBuild")))
					.hostedZone().id();
			return this.zone(route53, id);
		}
	}

	/**
	 * Indicates whether the domain answers from the hosted zone's name servers,
	 * as set where it was bought.
	 *
	 * @param domain Domain.
	 * @param zone   {@link Zone}.
	 * @return <code>true</code> once it does.
	 */
	public boolean isDelegated(String domain, Zone zone) {
		TreeSet<String> answered = new TreeSet<>();
		for (String server : this.nameServersOf.apply(check(domain))) {
			answered.add(normalise(server));
		}
		TreeSet<String> expected = new TreeSet<>();
		zone.nameServers().forEach((server) -> expected.add(normalise(server)));
		return !answered.isEmpty() && answered.equals(expected);
	}

	private static String normalise(String server) {
		String name = server.trim().toLowerCase(Locale.ROOT);
		return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
	}

	private Zone zone(Route53Client route53, String id) {
		String zoneId = id.replaceFirst("^/hostedzone/", "");
		List<String> servers = new ArrayList<>(
				route53.getHostedZone((request) -> request.id(zoneId)).delegationSet().nameServers());
		return new Zone(zoneId, List.copyOf(servers));
	}

	private Route53Client route53() {
		return this.access.configure(Route53Client.builder(), ROUTE_53_REGION).build();
	}

	/**
	 * Looks up the name servers a domain answers from, in DNS, with only the JDK.
	 *
	 * @param domain    Domain.
	 * @param dnsServer DNS server to ask, such as <code>dns://127.0.0.1:5353</code>
	 *                  for a stand in, or <code>null</code> for the computer's
	 *                  own.
	 * @return Name servers, none when it does not answer.
	 */
	public static List<String> lookUpNameServers(String domain, String dnsServer) {
		Hashtable<String, String> environment = new Hashtable<>();
		environment.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
		if ((dnsServer != null) && !dnsServer.isBlank()) {
			environment.put("java.naming.provider.url", dnsServer.trim());
		}
		// Found through the thread's class loader, and Maven's for a plugin has
		// not the JDK's own DNS, so every domain would seem not to answer
		Thread thread = Thread.currentThread();
		ClassLoader loader = thread.getContextClassLoader();
		thread.setContextClassLoader(ClassLoader.getPlatformClassLoader());
		try {
			InitialDirContext dns = new InitialDirContext(environment);
			try {
				Attributes attributes = dns.getAttributes(domain, new String[] { "NS" });
				Attribute ns = attributes.get("NS");
				List<String> servers = new ArrayList<>();
				if (ns != null) {
					NamingEnumeration<?> each = ns.getAll();
					while (each.hasMore()) {
						servers.add(String.valueOf(each.next()));
					}
				}
				return servers;
			} finally {
				dns.close();
			}
		} catch (NamingException ex) {
			return List.of(); // not answering yet
		} finally {
			thread.setContextClassLoader(loader);
		}
	}

}
