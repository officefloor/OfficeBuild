package net.officefloor.build.mcp;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * <p>
 * A page on this machine where the person types a password, so it goes from
 * them to the server without passing through the AI model, as MCP asks.
 * <p>
 * Each request has its own address holding a random token, answers once, and
 * is reached only from this machine. The password is checked on the page, so
 * a slip is caught while the person is there, and is held in memory only.
 *
 * @author Daniel Sagenschneider
 */
public class PasswordPage implements AutoCloseable {

	private static final SecureRandom RANDOM = new SecureRandom();

	/**
	 * A request for a password.
	 */
	public static class Request {

		private final String id;

		private final String purpose;

		private final URI address;

		private final Function<String, String> check;

		private final CompletableFuture<String> password = new CompletableFuture<>();

		private Request(String id, String purpose, URI address, Function<String, String> check) {
			this.id = id;
			this.purpose = purpose;
			this.address = address;
			this.check = check;
		}

		/**
		 * Obtains the id of the request.
		 *
		 * @return Id.
		 */
		public String getId() {
			return this.id;
		}

		/**
		 * Obtains the address the person opens to type the password.
		 *
		 * @return Address.
		 */
		public URI getAddress() {
			return this.address;
		}

		/**
		 * Obtains the password, once typed.
		 *
		 * @return Password, or empty if not yet typed.
		 */
		public Optional<String> getPassword() {
			return Optional.ofNullable(this.password.getNow(null));
		}

		/**
		 * Waits for the person to type the password.
		 *
		 * @param timeout Longest to wait.
		 * @return Password, or empty if not typed in time.
		 * @throws InterruptedException If interrupted.
		 */
		public Optional<String> await(Duration timeout) throws InterruptedException {
			try {
				return Optional.of(this.password.get(timeout.toMillis(), TimeUnit.MILLISECONDS));
			} catch (TimeoutException ex) {
				return Optional.empty();
			} catch (java.util.concurrent.ExecutionException ex) {
				return Optional.empty();
			}
		}

		/**
		 * Never shows the password.
		 */
		@Override
		public String toString() {
			return "PasswordPage.Request[" + this.purpose + "]";
		}
	}

	private final HttpServer server;

	private final Map<String, Request> requests = new ConcurrentHashMap<>();

	/**
	 * Starts the page on this machine only, on a free port.
	 *
	 * @throws IOException If fails to start.
	 */
	public PasswordPage() throws IOException {
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		this.server.createContext("/password/", this::handle);
		this.server.start();
	}

	/**
	 * Requests a password.
	 *
	 * @param purpose What it is for, in plain words, such as "the password of
	 *                user daniel".
	 * @param check   Checks the password, giving what is wrong in plain words,
	 *                or <code>null</code> when acceptable.
	 * @return {@link Request}.
	 */
	public Request request(String purpose, Function<String, String> check) {
		byte[] token = new byte[24];
		RANDOM.nextBytes(token);
		String id = Base64.getUrlEncoder().withoutPadding().encodeToString(token);
		URI address = URI.create("http://127.0.0.1:" + this.server.getAddress().getPort() + "/password/" + id);
		Request request = new Request(id, purpose, address, check);
		this.requests.put(id, request);
		return request;
	}

	/**
	 * Obtains a request by its id.
	 *
	 * @param id Id.
	 * @return {@link Request}, or empty if none.
	 */
	public Optional<Request> getRequest(String id) {
		return Optional.ofNullable(this.requests.get(id));
	}

	/**
	 * Forgets a request, and its password.
	 *
	 * @param id Id.
	 */
	public void forget(String id) {
		this.requests.remove(id);
	}

	private void handle(HttpExchange exchange) throws IOException {
		try {
			String id = exchange.getRequestURI().getPath().substring("/password/".length());
			Request request = this.requests.get(id);
			if ((request == null) || request.password.isDone()) {
				this.respond(exchange, 404, page("This page has expired",
						"<p>Ask your assistant for a new page.</p>"));
				return;
			}
			switch (exchange.getRequestMethod()) {
			case "GET":
				this.respond(exchange, 200, form(request, null));
				break;
			case "POST":
				Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(),
						StandardCharsets.UTF_8));
				String password = form.getOrDefault("password", "");
				String again = form.getOrDefault("again", "");
				String problem = !password.equals(again) ? "They differ. Type it again"
						: (request.check != null) ? request.check.apply(password) : null;
				if (problem != null) {
					this.respond(exchange, 200, form(request, problem));
				} else {
					request.password.complete(password);
					this.respond(exchange, 200, page("Thank you",
							"<p>Your password is set. You can close this page and go back to your assistant.</p>"));
				}
				break;
			default:
				this.respond(exchange, 405, page("Not allowed", ""));
			}
		} finally {
			exchange.close();
		}
	}

	private static Map<String, String> parse(String body) {
		Map<String, String> values = new HashMap<>();
		for (String pair : body.split("&")) {
			int equals = pair.indexOf('=');
			if (equals > 0) {
				values.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
						URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
			}
		}
		return values;
	}

	private static String escape(String text) {
		return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
	}

	private static String form(Request request, String problem) {
		return page("Type the password",
				"<p>For " + escape(request.purpose) + ". It goes straight to OfficeBuild on this computer, never"
						+ " to the AI.</p>"
						+ ((problem != null) ? "<p class=\"problem\">" + escape(problem) + "</p>" : "")
						+ "<form method=\"post\">"
						+ "<label>Password <input type=\"password\" name=\"password\" autocomplete=\"new-password\" autofocus required></label>"
						+ "<label>Again <input type=\"password\" name=\"again\" autocomplete=\"new-password\" required></label>"
						+ "<button type=\"submit\">Set the password</button></form>");
	}

	private static String page(String title, String body) {
		return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">"
				+ "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><title>" + escape(title)
				+ "</title><style>body{font-family:system-ui,sans-serif;max-width:28rem;margin:3rem auto;padding:0 1rem}"
				+ "label{display:block;margin:1rem 0}input{display:block;width:100%;padding:.5rem;font-size:1rem}"
				+ "button{padding:.6rem 1rem;font-size:1rem}.problem{color:#b00020}</style></head><body><h1>"
				+ escape(title) + "</h1>" + body + "</body></html>";
	}

	private void respond(HttpExchange exchange, int status, String html) throws IOException {
		byte[] body = html.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
		exchange.getResponseHeaders().set("Cache-Control", "no-store");
		exchange.getResponseHeaders().set("Content-Security-Policy",
				"default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'");
		exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
		exchange.sendResponseHeaders(status, body.length);
		try (OutputStream output = exchange.getResponseBody()) {
			output.write(body);
		}
	}

	@Override
	public void close() {
		this.server.stop(0);
		this.requests.clear();
	}

}
