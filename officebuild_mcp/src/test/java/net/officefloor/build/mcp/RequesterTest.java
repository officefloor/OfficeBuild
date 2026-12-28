package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Tests the {@link Requester} sends requests only to the application, signing
 * in seed users by their name and keeping their sessions.
 *
 * @author Daniel Sagenschneider
 */
public class RequesterTest {

	@TempDir
	Path project;

	private HttpServer server;

	private String address;

	/**
	 * Each request the stand in answered: its method, path, session cookie and
	 * body hash header.
	 */
	private final List<List<String>> answered = new CopyOnWriteArrayList<>();

	private final Requester requester = new Requester();

	@BeforeEach
	public void setUp() throws Exception {
		// Seed users, as the sign in component's seed data has them
		Files.createDirectories(this.project.resolve("seed/users"));
		Files.writeString(this.project.resolve("seed/users/officecloud.json"),
				"{ \"alice\": { \"password\": \"try-it-locally\", \"groups\": [ \"admin\" ] },"
						+ " \"bob\": { \"password\": \"wrong-one\", \"groups\": [] } }");

		// A stand in for the application: its sign in, and who is signed in
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		this.server.createContext("/", (exchange) -> {
			String cookie = exchange.getRequestHeaders().getFirst("Cookie");
			byte[] body = exchange.getRequestBody().readAllBytes();
			this.answered.add(List.of(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
					String.valueOf(cookie), String.valueOf(exchange.getRequestHeaders().getFirst(Requester.BODY_HASH))));
			String path = exchange.getRequestURI().getPath();
			exchange.getResponseHeaders().add("Set-Cookie", "jsessionid=other; Path=/");
			if (path.equals("/api/auth/login")) {
				String sent = new String(body, StandardCharsets.UTF_8);
				if (sent.contains("\"try-it-locally\"")) {
					exchange.getResponseHeaders().add("Set-Cookie",
							"__Host-officecloud_session=secret-of-alice; HttpOnly; Secure; Path=/");
					send(exchange, 200, "{\"username\":\"alice\"}");
				} else {
					send(exchange, 401, "{\"error\":\"refused\"}");
				}
			} else if (path.equals("/.local/seed")) {
				// A stand in for a provider: the seed user is checked, then sent on
				// through the application's own sign in, and back to it
				if (new String(body, StandardCharsets.UTF_8).contains("\"try-it-locally\"")) {
					exchange.getResponseHeaders().add("Set-Cookie", "seeded=alice; Path=/.local/");
					redirect(exchange, "/api/auth/login/provider");
				} else {
					send(exchange, 401, "");
				}
			} else if (path.equals("/api/auth/login/provider")) {
				exchange.getResponseHeaders().add("Set-Cookie", "flow=started; Path=/");
				redirect(exchange, this.address + "/.local/authorize");
			} else if (path.equals("/.local/authorize")) {
				exchange.getResponseHeaders().add("Set-Cookie", "seeded=; Max-Age=0; Path=/.local/");
				redirect(exchange, (cookie != null) && cookie.contains("seeded=alice") ? "/api/auth/callback?code=1"
						: "/api/auth/callback?error=refused");
			} else if (path.equals("/api/auth/callback")) {
				if ((cookie != null) && cookie.contains("flow=started") && exchange.getRequestURI().toString().contains("code=1")) {
					exchange.getResponseHeaders().add("Set-Cookie",
							"__Host-officecloud_session=secret-of-alice; HttpOnly; Secure; Path=/");
				}
				send(exchange, 200, "Signed in");
			} else if (path.equals("/.local/elsewhere")) {
				exchange.getResponseHeaders().add("Set-Cookie", "seeded=alice; Path=/.local/");
				redirect(exchange, "https://provider.example.com/authorize");
			} else if (path.equals("/api/auth/logout")) {
				exchange.getResponseHeaders().add("Set-Cookie",
						"__Host-officecloud_session=x; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/");
				send(exchange, 204, "");
			} else if (path.equals("/api/me")) {
				if ((cookie != null) && cookie.contains("__Host-officecloud_session=secret-of-alice")) {
					send(exchange, 200, "{\"username\":\"alice\"}");
				} else {
					send(exchange, 401, "");
				}
			} else {
				send(exchange, 200, new String(body, StandardCharsets.UTF_8));
			}
		});
		this.server.start();
		this.address = "http://127.0.0.1:" + this.server.getAddress().getPort();
	}

	@AfterEach
	public void tearDown() {
		this.server.stop(0);
	}

	private static void send(HttpExchange exchange, int status, String body) throws java.io.IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
		if (bytes.length > 0) {
			exchange.getResponseBody().write(bytes);
		}
		exchange.close();
	}

	private static void redirect(HttpExchange exchange, String location) throws java.io.IOException {
		exchange.getResponseHeaders().add("Location", location);
		send(exchange, 303, "");
	}

	private void started() throws Exception {
		this.requester.started(this.address, null);
		this.requester.signIns(List.of("/api/auth/login"));
	}

	@Test
	public void readsMessages() throws Exception {
		assertEquals("not_running", this.requester.readMessages(null).details().get("status"));
		this.requester.started(this.address, null);
		assertEquals("sends_none", this.requester.readMessages(null).details().get("status"));

		// As OfficeCloud lists them
		this.server.createContext("/.local/messages/list.json", (exchange) -> send(exchange, 200,
				"{\"messages\":[{\"id\":\"ses-2\",\"kind\":\"email\",\"to\":\"ada@example.com\",\"subject\":\"Receipt\","
						+ "\"sent\":1766880000000,\"text\":\"Thank you\",\"html\":\"<b>Thank you</b>\"},"
						+ "{\"id\":\"cognito-1\",\"kind\":\"email\",\"to\":\"bob@example.com\",\"sent\":1766870000000,"
						+ "\"text\":\"Code: 123\"}]}"));
		this.requester.messages("/.local/messages/list.json");

		// Listed without what they say
		Requester.Answer list = this.requester.readMessages(null);
		assertTrue(list.isAnswered());
		assertEquals("read", list.details().get("status"));
		assertEquals(2, list.details().get("sent"));
		assertTrue(list.message().contains("ada@example.com") && list.message().contains("2025-12-28T00:00:00Z"),
				list.message());
		assertFalse(list.message().contains("Thank you") || list.message().contains("123"), list.message());

		// One read whole
		Requester.Answer one = this.requester.readMessages("ses-2");
		assertTrue(one.message().contains("<b>Thank you</b>") && !one.message().contains("bob"), one.message());
		assertEquals("unknown_message", this.requester.readMessages("other").details().get("status"));

		// Gone once stopped
		this.requester.stopped();
		assertEquals("not_running", this.requester.readMessages(null).details().get("status"));
	}

	@Test
	public void onlyWhileRunning() {
		Requester.Answer answer = this.requester.request(this.project, "GET", "/api/me", null, null, "signed_out");
		assertFalse(answer.isAnswered());
		assertEquals("not_running", answer.details().get("status"));
		assertTrue(this.answered.isEmpty());
	}

	@Test
	public void signedOut() throws Exception {
		this.started();
		Requester.Answer answer = this.requester.request(this.project, "GET", "/api/me", null, null, "signed_out");
		assertTrue(answer.isAnswered());
		assertEquals("answered", answer.details().get("status"));
		assertEquals(401, answer.details().get("code"));
		assertEquals(List.of(List.of("GET", "/api/me", "null", "null")), this.answered);
	}

	@Test
	public void signsInASeedUserOnceAndKeepsTheirSession() throws Exception {
		this.started();
		Requester.Answer first = this.requester.request(this.project, "GET", "/api/me", null, null, "alice");
		assertEquals(200, first.details().get("code"));
		Requester.Answer again = this.requester.request(this.project, "GET", "/api/me?full=true", null, null, "alice");
		assertEquals(200, again.details().get("code"));

		// Signed in once, through the sign in, with the body's hash
		assertEquals(3, this.answered.size());
		assertEquals("/api/auth/login", this.answered.get(0).get(1));
		assertEquals(Requester.sha256(
				"{\"username\":\"alice\",\"password\":\"try-it-locally\"}".getBytes(StandardCharsets.UTF_8)).length(),
				this.answered.get(0).get(3).length());
		assertTrue(this.answered.get(1).get(2).contains("__Host-officecloud_session=secret-of-alice"),
				this.answered.get(1).get(2));
		assertEquals("/api/me?full=true", this.answered.get(2).get(1));

		// Signed out is still signed out
		assertEquals(401, this.requester.request(this.project, "GET", "/api/me", null, null, "signed_out").details()
				.get("code"));
	}

	@Test
	public void signsInThroughTheApplicationsOwnAddresses() throws Exception {
		this.started();
		this.requester.signIns(List.of("/.local/seed"));
		Requester.Answer answer = this.requester.request(this.project, "GET", "/api/me", null, null, "alice");
		assertEquals(200, answer.details().get("code"));
		assertEquals(List.of("/.local/seed", "/api/auth/login/provider", "/.local/authorize", "/api/auth/callback?code=1",
				"/api/me"), this.answered.stream().map((request) -> request.get(1)).toList());
		assertEquals("POST", this.answered.get(0).get(0));
		assertEquals("GET", this.answered.get(1).get(0));
	}

	@Test
	public void neverSignsInElsewhere() throws Exception {
		this.started();
		this.requester.signIns(List.of("/.local/elsewhere"));
		Requester.Answer answer = this.requester.request(this.project, "GET", "/api/me", null, null, "alice");
		assertFalse(answer.isAnswered());
		assertEquals("not_signed_in", answer.details().get("status"));
		assertEquals(List.of("/.local/elsewhere"), this.answered.stream().map((request) -> request.get(1)).toList());
	}

	@Test
	public void neverShowsTheSession() throws Exception {
		this.started();
		this.requester.request(this.project, "GET", "/api/me", null, null, "alice");
		Requester.Answer out = this.requester.request(this.project, "POST", "/api/auth/logout", null, "", "alice");
		assertEquals(204, out.details().get("code"));
		assertFalse(out.message().contains("secret-of-alice"), out.message());

		// Signing out ends the session, though not every cookie, so the next
		// request is signed in afresh
		this.requester.request(this.project, "GET", "/api/me", null, null, "alice");
		assertEquals(5, this.answered.size());
		assertEquals("/api/auth/login", this.answered.get(3).get(1));
		Requester.Answer signedIn = this.requester.request(this.project, "POST", "/api/auth/login", null, "{}",
				"signed_out");
		assertNull(signedIn.details().get("cookies"));
		assertFalse(String.valueOf(signedIn.details().get("headers")).contains("secret"),
				String.valueOf(signedIn.details().get("headers")));
	}

	@Test
	public void sendsTheBodyWithItsHash() throws Exception {
		this.started();
		Requester.Answer answer = this.requester.request(this.project, "POST", "/api/orders",
				Map.of("Content-Type", "application/json"), "{\"name\":\"<script>\"}", "signed_out");
		assertEquals("{\"name\":\"<script>\"}", answer.details().get("body"));
		assertEquals(Requester.sha256("{\"name\":\"<script>\"}".getBytes(StandardCharsets.UTF_8)),
				this.answered.get(0).get(3));

		// A hash given is sent as given, to attack it
		this.requester.request(this.project, "POST", "/api/orders", Map.of(Requester.BODY_HASH, "not-a-hash"), "{}",
				"signed_out");
		assertEquals("not-a-hash", this.answered.get(1).get(3));
	}

	@Test
	public void onlyTheApplication() throws Exception {
		this.started();
		for (String path : List.of("http://example.com/", "//example.com/", "api/me", "/api/me bad", "\\\\x")) {
			Requester.Answer answer = this.requester.request(this.project, "GET", path, null, null, "signed_out");
			assertEquals("not_allowed", answer.details().get("status"), path);
		}
		assertEquals("not_allowed",
				this.requester.request(this.project, "TRACE", "/", null, null, "signed_out").details().get("status"));
		assertEquals("not_allowed", this.requester
				.request(this.project, "GET", "/", Map.of("Host", "example.com"), null, "signed_out").details()
				.get("status"));
		assertTrue(this.answered.isEmpty());
	}

	@Test
	public void onlySeedUsers() throws Exception {
		this.started();
		assertEquals("unknown_user",
				this.requester.request(this.project, "GET", "/api/me", null, null, "mallory").details().get("status"));
		assertEquals("not_signed_in",
				this.requester.request(this.project, "GET", "/api/me", null, null, "bob").details().get("status"));

		// No sign in described
		this.requester.signIns(List.of());
		assertEquals("no_sign_in",
				this.requester.request(this.project, "GET", "/api/me", null, null, "alice").details().get("status"));
	}

	@Test
	public void sessionsEndWhenStopped() throws Exception {
		this.started();
		this.requester.request(this.project, "GET", "/api/me", null, null, "alice");
		this.requester.stopped();
		assertEquals("not_running",
				this.requester.request(this.project, "GET", "/api/me", null, null, "alice").details().get("status"));
		this.started();
		this.requester.request(this.project, "GET", "/api/me", null, null, "alice");
		assertEquals(4, this.answered.size(), "Signed in again, as the seed data loads afresh");
	}

}
