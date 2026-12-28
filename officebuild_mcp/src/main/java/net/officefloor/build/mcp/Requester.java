package net.officefloor.build.mcp;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Sends requests to the application running locally, and nowhere else, as one
 * trying to break in would, so it can be attacked before a release.
 * <p>
 * Each request is sent as someone: {@link #SIGNED_OUT}, or a seed user by their
 * name. A seed user is signed in by this, with the password in
 * <code>seed/users</code>, through the sign in the application's parts
 * describe, and their session is kept for their later requests. So the AI
 * names who it is to attack the endpoints with their session. The sign in
 * itself the AI attacks as {@link #SIGNED_OUT}, with the seed users' passwords.
 * The application records each request it answers, with who made it.
 *
 * @author Daniel Sagenschneider
 */
public class Requester {

	/**
	 * Who sends a request without signing in.
	 */
	public static final String SIGNED_OUT = "signed_out";

	/**
	 * Methods a request may have.
	 */
	public static final List<String> METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

	/**
	 * Header of the body's SHA 256, which the application's address requires of
	 * a request with a body, as AWS's does.
	 */
	static final String BODY_HASH = "x-amz-content-sha256";

	/**
	 * Most of a body answered, so the AI's context stays small.
	 */
	static final int MAX_BODY = 64 * 1024;

	/**
	 * Most of a body sent.
	 */
	static final int MAX_SENT = 1024 * 1024;

	/**
	 * Most messages listed, the newest.
	 */
	static final int MAX_MESSAGES = 50;

	/**
	 * Headers set by the connection, never by the request.
	 */
	private static final Set<String> RESTRICTED = Set.of("connection", "content-length", "expect", "host", "upgrade");

	/**
	 * Longest to wait for an answer.
	 */
	private static final Duration TIMEOUT = Duration.ofSeconds(30);

	/**
	 * Most addresses a sign in sends on through.
	 */
	private static final int MAX_SIGN_IN_HOPS = 5;

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * What a request gave.
	 *
	 * @param isAnswered Whether the application answered.
	 * @param message    What happened, for the AI.
	 * @param details    Details: the fixed <code>status</code>, and once
	 *                   answered, the answer's <code>code</code>,
	 *                   <code>headers</code> and <code>body</code>.
	 */
	public record Answer(boolean isAnswered, String message, Map<String, Object> details) {
	}

	/**
	 * Address of the application running, or <code>null</code>.
	 */
	private String address = null;

	/**
	 * Client trusting only the application's certificate.
	 */
	private HttpClient client = null;

	/**
	 * Paths where a seed user signs in.
	 */
	private List<String> signIns = List.of();

	/**
	 * Path listing the messages the application sent people, or
	 * <code>null</code> when it can send none.
	 */
	private String messages = null;

	/**
	 * Cookies kept for each seed user, by their name, then the cookie's name.
	 */
	private final Map<String, Map<String, String>> cookies = new LinkedHashMap<>();

	/**
	 * Names of the cookies signing in set, for each seed user. Once one is
	 * ended, such as by signing out, the user is signed in afresh.
	 */
	private final Map<String, Set<String>> sessions = new LinkedHashMap<>();

	/**
	 * The application started, so requests go to it. Sessions from before are
	 * gone, as its seed data loads afresh.
	 *
	 * @param address     Address, such as <code>https://localhost:8443</code>.
	 * @param certificate File of its certificate, the only one trusted, beside
	 *                    the run's <code>run.json</code>. May be
	 *                    <code>null</code> for an address over HTTP.
	 * @throws Exception If fails to trust the certificate.
	 */
	public synchronized void started(String address, Path certificate) throws Exception {
		HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
				.followRedirects(HttpClient.Redirect.NEVER);
		List<String> signIns = List.of();
		String messages = null;
		if (certificate != null) {
			builder.sslContext(trusting(certificate));
			Path run = certificate.resolveSibling("run.json");
			if (Files.isRegularFile(run)) {
				JsonNode described = mapper.readTree(Files.readString(run));
				messages = described.path("messages").asString(null);
				List<String> found = new java.util.ArrayList<>();
				described.path("signIns").forEach((path) -> found.add(path.asString()));
				signIns = List.copyOf(found);
			}
		}
		this.address = address.endsWith("/") ? address.substring(0, address.length() - 1) : address;
		this.client = builder.build();
		this.signIns = signIns;
		this.messages = messages;
		this.cookies.clear();
		this.sessions.clear();
	}

	/**
	 * The application stopped.
	 */
	public synchronized void stopped() {
		this.address = null;
		this.client = null;
		this.signIns = List.of();
		this.messages = null;
		this.cookies.clear();
		this.sessions.clear();
	}

	/**
	 * Specifies where seed users sign in, for testing an application served
	 * over HTTP.
	 *
	 * @param paths Paths.
	 */
	synchronized void signIns(List<String> paths) {
		this.signIns = List.copyOf(paths);
	}

	/**
	 * Specifies the path listing the messages, for testing an application
	 * served over HTTP.
	 *
	 * @param path Path.
	 */
	synchronized void messages(String path) {
		this.messages = path;
	}

	/**
	 * Reads the messages the application sent people, such as emails, caught as
	 * it runs locally.
	 *
	 * @param id Id of the message to read whole, or <code>null</code> to list
	 *           them, newest first, without what they say.
	 * @return {@link Answer}, with <code>status</code> <code>read</code>.
	 */
	public synchronized Answer readMessages(String id) {
		if ((this.address == null) || (this.client == null)) {
			return refused("not_running", "The application is not running. Use run first.");
		}
		if (this.messages == null) {
			return refused("sends_none", "The application has no component that sends messages");
		}
		try {
			HttpResponse<String> response = this.client.send(
					HttpRequest.newBuilder(URI.create(this.address + this.messages)).timeout(TIMEOUT).GET().build(),
					HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() != 200) {
				return refused("failed", "The messages could not be read: answered " + response.statusCode());
			}
			List<Map<String, Object>> found = new java.util.ArrayList<>();
			for (JsonNode message : mapper.readTree(response.body()).path("messages")) {
				@SuppressWarnings("unchecked")
				Map<String, Object> read = mapper.convertValue(message, LinkedHashMap.class);
				read.computeIfPresent("sent",
						(name, sent) -> java.time.Instant.ofEpochMilli(((Number) sent).longValue()).toString());
				if ((id == null) || id.isBlank()) {
					read.remove("text");
					read.remove("html");
				} else if (!id.strip().equals(read.get("id"))) {
					continue;
				}
				found.add(read);
			}
			if ((id != null) && !id.isBlank() && found.isEmpty()) {
				return refused("unknown_message", "No message has that id. List them, as they clear when the"
						+ " application is run again.");
			}
			List<Map<String, Object>> given = found.subList(0, Math.min(found.size(), MAX_MESSAGES));
			Map<String, Object> details = new LinkedHashMap<>();
			details.put("status", "read");
			details.put("sent", found.size());
			details.put("messages", given);
			return new Answer(true, given.isEmpty() ? "No message has been sent yet" : mapper.writeValueAsString(given),
					details);
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return refused("failed", "Interrupted reading the messages");
		} catch (Exception ex) {
			return refused("failed", "The messages could not be read: " + ex.getClass().getSimpleName());
		}
	}

	/**
	 * Sends a request to the application running.
	 *
	 * @param project Folder of the project, holding <code>seed/users</code>.
	 * @param method  Method.
	 * @param path    Path, with any query, such as <code>/api/orders?id=1</code>.
	 * @param headers Headers. May be <code>null</code>.
	 * @param body    Body. May be <code>null</code>.
	 * @param as      Who sends it: {@link #SIGNED_OUT} or a seed user's name.
	 * @return {@link Answer}.
	 */
	public synchronized Answer request(Path project, String method, String path, Map<String, String> headers,
			String body, String as) {
		if ((this.address == null) || (this.client == null)) {
			return refused("not_running", "The application is not running. Use run first.");
		}
		String verb = (method == null) ? "GET" : method.strip().toUpperCase(Locale.ROOT);
		if (!METHODS.contains(verb)) {
			return refused("not_allowed", "The method must be one of " + METHODS);
		}
		if ((path == null) || !path.startsWith("/") || path.startsWith("//") || path.contains("\\")
				|| path.chars().anyMatch((c) -> (c <= ' ') || (c == 0x7f))) {
			return refused("not_allowed", "The path must start with / and name a path of the application only");
		}
		URI uri;
		try {
			uri = URI.create(this.address + path);
		} catch (IllegalArgumentException ex) {
			return refused("not_allowed", "The path is not a valid address: " + ex.getMessage());
		}
		String who = ((as == null) || as.isBlank()) ? SIGNED_OUT : as.strip();
		if (!SIGNED_OUT.equals(who) && !this.isSignedIn(who)) {
			Answer signedIn = this.signIn(project, who);
			if (signedIn != null) {
				return signedIn;
			}
		}
		byte[] sent = (body == null) ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
		if (sent.length > MAX_SENT) {
			return refused("not_allowed", "The body is over " + MAX_SENT + " bytes");
		}
		try {
			HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(TIMEOUT)
					.method(verb, (body == null) ? HttpRequest.BodyPublishers.noBody()
							: HttpRequest.BodyPublishers.ofByteArray(sent));
			Map<String, String> given = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
			if (headers != null) {
				given.putAll(headers);
			}
			for (Map.Entry<String, String> header : given.entrySet()) {
				if (RESTRICTED.contains(header.getKey().toLowerCase(Locale.ROOT))) {
					return refused("not_allowed", "The header " + header.getKey() + " is set by the connection");
				}
				request.header(header.getKey(), String.valueOf(header.getValue()));
			}
			if ((body != null) && !given.containsKey(BODY_HASH)) {
				request.header(BODY_HASH, sha256(sent));
			}
			if (!given.containsKey("cookie") && !SIGNED_OUT.equals(who)) {
				String cookie = cookieHeader(this.cookies.get(who));
				if (!cookie.isEmpty()) {
					request.header("Cookie", cookie);
				}
			}
			HttpResponse<byte[]> response = this.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
			if (!SIGNED_OUT.equals(who)) {
				keep(this.cookies.get(who), response);
			}
			return answered(verb, path, who, response);
		} catch (IllegalArgumentException ex) {
			return refused("not_allowed", "The request is not valid: " + ex.getMessage());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return refused("failed", "Interrupted sending the request");
		} catch (Exception ex) {
			return refused("failed", "The application did not answer: " + ex.getClass().getSimpleName()
					+ ((ex.getMessage() == null) ? "" : ": " + ex.getMessage()));
		}
	}

	/**
	 * Signs a seed user in, keeping their session.
	 *
	 * @return {@link Answer} when not signed in, or <code>null</code> once
	 *         signed in.
	 */
	private Answer signIn(Path project, String who) {
		String password = password(project, who);
		if (password == null) {
			return refused("unknown_user", who + " is not a seed user in seed/users. Use " + SIGNED_OUT
					+ " or a seed user's name.");
		}
		if (this.signIns.isEmpty()) {
			return refused("no_sign_in", "The application has no sign in for seed users");
		}
		Map<String, String> jar = new LinkedHashMap<>();
		try {
			byte[] body = mapper.writeValueAsBytes(Map.of("username", who, "password", password));
			HttpRequest request = HttpRequest.newBuilder(URI.create(this.address + this.signIns.get(0)))
					.timeout(TIMEOUT).header("Content-Type", "application/json").header(BODY_HASH, sha256(body))
					.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
			HttpResponse<byte[]> response = this.client.send(request, HttpResponse.BodyHandlers.ofByteArray());
			keep(jar, response);

			// A sign in may send on through the application's own addresses, such as
			// through a stand in for a provider, keeping the cookies each sets
			for (int hop = 0; (hop < MAX_SIGN_IN_HOPS) && isRedirect(response.statusCode()); hop++) {
				URI next = this.onApplication(request.uri(), response.headers().firstValue("Location").orElse(null));
				if (next == null) {
					return refused("not_signed_in", who + " could not be signed in: the sign in sent elsewhere");
				}
				HttpRequest.Builder follow = HttpRequest.newBuilder(next).timeout(TIMEOUT).GET();
				String cookie = cookieHeader(jar);
				if (!cookie.isEmpty()) {
					follow.header("Cookie", cookie);
				}
				request = follow.build();
				response = this.client.send(request, HttpResponse.BodyHandlers.ofByteArray());
				keep(jar, response);
			}
			if ((response.statusCode() != 200) || jar.isEmpty()) {
				return refused("not_signed_in", who + " could not be signed in: the sign in answered "
						+ response.statusCode());
			}
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return refused("failed", "Interrupted signing in " + who);
		} catch (Exception ex) {
			return refused("not_signed_in", who + " could not be signed in: " + ex.getClass().getSimpleName());
		}
		this.cookies.put(who, jar);
		this.sessions.put(who, Set.copyOf(jar.keySet()));
		return null;
	}

	/**
	 * Indicates whether a status sends on to another address.
	 */
	private static boolean isRedirect(int status) {
		return (status == 301) || (status == 302) || (status == 303) || (status == 307) || (status == 308);
	}

	/**
	 * Resolves where a sign in sends on to, only when on the application.
	 *
	 * @param from     Address answered.
	 * @param location Location given.
	 * @return Address on the application, or <code>null</code> when elsewhere
	 *         or not given.
	 */
	private URI onApplication(URI from, String location) {
		if ((location == null) || location.isBlank()) {
			return null;
		}
		try {
			URI next = from.resolve(location.strip());
			URI application = URI.create(this.address);
			return (java.util.Objects.equals(application.getScheme(), next.getScheme())
					&& java.util.Objects.equals(application.getHost(), next.getHost())
					&& (application.getPort() == next.getPort())) ? next : null;
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	/**
	 * Indicates whether a seed user still has every cookie signing in set.
	 */
	private boolean isSignedIn(String who) {
		Map<String, String> jar = this.cookies.get(who);
		return (jar != null) && jar.keySet().containsAll(this.sessions.getOrDefault(who, Set.of()));
	}

	/**
	 * Finds a seed user's password, in any pool of <code>seed/users</code>.
	 */
	static String password(Path project, String who) {
		Path users = project.resolve("seed").resolve("users");
		if (!Files.isDirectory(users)) {
			return null;
		}
		try (Stream<Path> files = Files.list(users)) {
			for (Path file : files.filter((file) -> file.getFileName().toString().endsWith(".json")).sorted()
					.toList()) {
				JsonNode user = mapper.readTree(Files.readString(file)).path(who);
				if (user.path("password").isString()) {
					return user.path("password").stringValue();
				}
			}
		} catch (Exception ex) {
			return null;
		}
		return null;
	}

	/**
	 * Gives what the application answered. The values of cookies it sets are
	 * kept here, never shown, as they hold the session.
	 */
	private static Answer answered(String method, String path, String who, HttpResponse<byte[]> response) {
		Map<String, Object> headers = new TreeMap<>();
		for (Map.Entry<String, List<String>> header : response.headers().map().entrySet()) {
			if (header.getKey().equalsIgnoreCase("set-cookie")) {
				headers.put(header.getKey(), header.getValue().stream()
						.map((cookie) -> cookie.split("=", 2)[0].strip() + "=(kept)").toList());
			} else {
				headers.put(header.getKey(), (header.getValue().size() == 1) ? header.getValue().get(0)
						: header.getValue());
			}
		}
		byte[] bytes = response.body();
		boolean cut = bytes.length > MAX_BODY;
		String body = new String(bytes, 0, Math.min(bytes.length, MAX_BODY), StandardCharsets.UTF_8);
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("status", "answered");
		details.put("code", response.statusCode());
		details.put("headers", headers);
		details.put("body", body);
		if (cut) {
			details.put("cut", true);
		}
		return new Answer(true, method + " " + path + " as " + who + " answered " + response.statusCode()
				+ (body.isEmpty() ? "" : ": " + body), details);
	}

	private static Answer refused(String status, String message) {
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("status", status);
		details.put("message", message);
		return new Answer(false, message, details);
	}

	/**
	 * Keeps the cookies an answer sets, removing those it ends.
	 */
	private static void keep(Map<String, String> jar, HttpResponse<?> response) {
		for (String cookie : response.headers().allValues("set-cookie")) {
			String[] parts = cookie.split(";");
			String[] pair = parts[0].split("=", 2);
			if (pair.length != 2) {
				continue;
			}
			String name = pair[0].strip();
			String value = pair[1].strip();
			boolean ended = value.isEmpty();
			for (int i = 1; i < parts.length; i++) {
				String attribute = parts[i].strip().toLowerCase(Locale.ROOT);
				if (attribute.equals("max-age=0") || attribute.startsWith("max-age=-")) {
					ended = true;
				} else if (attribute.startsWith("expires=")) {
					try {
						ended |= java.time.ZonedDateTime
								.parse(parts[i].strip().substring("expires=".length()),
										java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
								.isBefore(java.time.ZonedDateTime.now());
					} catch (java.time.format.DateTimeParseException ex) {
						// Not a date understood, so left as is
					}
				}
			}
			if (ended) {
				jar.remove(name);
			} else {
				jar.put(name, value);
			}
		}
	}

	private static String cookieHeader(Map<String, String> jar) {
		StringBuilder header = new StringBuilder();
		for (Map.Entry<String, String> cookie : jar.entrySet()) {
			header.append(header.isEmpty() ? "" : "; ").append(cookie.getKey()).append('=').append(cookie.getValue());
		}
		return header.toString();
	}

	static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	/**
	 * Trusts only the certificates in a PEM file.
	 */
	private static SSLContext trusting(Path certificate) throws Exception {
		KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
		store.load(null, null);
		int index = 0;
		for (Certificate each : CertificateFactory.getInstance("X.509")
				.generateCertificates(new ByteArrayInputStream(Files.readAllBytes(certificate)))) {
			store.setCertificateEntry("application-" + index++, each);
		}
		TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
		trust.init(store);
		SSLContext context = SSLContext.getInstance("TLS");
		context.init(null, trust.getTrustManagers(), null);
		return context;
	}

}
