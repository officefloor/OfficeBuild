package net.officefloor.build.run;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

import net.officefloor.cloud.awsemulator.lambda.FunctionInvoker;
import net.officefloor.cloud.cloudformation.SessionLookupType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * <p>
 * Records each request the application answers, one JSON line each: its
 * <code>time</code>, <code>method</code>, its <code>path</code> as the API
 * names it, such as <code>/api/orders/{id}</code>, its <code>status</code>,
 * and the signed in <code>user</code> and their <code>groups</code>, left out
 * when signed out. Never a body, a header's value or a password.
 * <p>
 * So an attack on the application is proven made, not only reported. The
 * user is the one the request's session belongs to, looked up before the
 * application answers, through the sessions the application describes, so a
 * sign out is still recorded as who made it. Looking only reads, so never
 * changes what the application sees.
 *
 * @author Daniel Sagenschneider
 */
public class RequestRecorder implements FunctionInvoker {

	/**
	 * Folder of the API's paths on the class path.
	 */
	private static final String API_FOLDER = "officefloor/rest";

	/**
	 * Methods an API's path is named with.
	 */
	private static final List<String> METHODS = List.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * Lists the endpoints of the API in the folders of the class path, from the
	 * paths in <code>officefloor/rest</code>, such as
	 * <code>GET /api/orders/{id}</code> for
	 * <code>api/orders/{id}.GET.yml</code>.
	 *
	 * @param classPath Class path of the function.
	 * @return Endpoints, sorted.
	 */
	public static List<String> endpoints(List<String> classPath) {
		TreeSet<String> endpoints = new TreeSet<>();
		for (String entry : classPath) {
			Path api = Path.of(entry).resolve(API_FOLDER);
			if (!Files.isDirectory(api)) {
				continue;
			}
			try (Stream<Path> files = Files.walk(api)) {
				files.filter(Files::isRegularFile).forEach((file) -> {
					String route = "/" + api.relativize(file).toString().replace('\\', '/');
					for (String method : METHODS) {
						String ending = "." + method + ".yml";
						if (route.endsWith(ending)) {
							endpoints.add(method + " " + route.substring(0, route.length() - ending.length()));
						}
					}
				});
			} catch (IOException | java.io.UncheckedIOException ex) {
				// Paths not readable, so requests are named by their own path
			}
		}
		return List.copyOf(endpoints);
	}

	private final FunctionInvoker function;

	private final Path file;

	private final List<String[]> endpoints = new ArrayList<>();

	private final SessionLookupType.Sessions sessions;

	private final Clock clock;

	/**
	 * Instantiate.
	 *
	 * @param function  Function answering the requests.
	 * @param file      File the requests are added to.
	 * @param endpoints Endpoints of the API, such as
	 *                  <code>GET /api/orders/{id}</code>.
	 * @param sessions  Sessions of the application, to look up who made each
	 *                  request.
	 * @param clock     {@link Clock}.
	 */
	public RequestRecorder(FunctionInvoker function, Path file, List<String> endpoints,
			SessionLookupType.Sessions sessions, Clock clock) {
		this.function = function;
		this.file = file;
		this.sessions = sessions;
		this.clock = clock;
		for (String endpoint : endpoints) {
			int space = endpoint.indexOf(' ');
			this.endpoints.add(new String[] { endpoint.substring(0, space), endpoint.substring(space + 1) });
		}
	}

	/**
	 * Names a request's path as the API does, such as
	 * <code>/api/orders/{id}</code> for <code>/api/orders/42</code>. The
	 * endpoint with the most of its path fixed is chosen.
	 *
	 * @param method  Method.
	 * @param rawPath Path requested, without its query.
	 * @return Path as the API names it, or the path requested when not of the
	 *         API.
	 */
	String name(String method, String rawPath) {
		String[] requested = segments(rawPath);
		String named = null;
		int mostFixed = -1;
		for (String[] endpoint : this.endpoints) {
			if (!endpoint[0].equalsIgnoreCase(method)) {
				continue;
			}
			String[] route = segments(endpoint[1]);
			if (route.length != requested.length) {
				continue;
			}
			int fixed = 0;
			boolean isMatch = true;
			for (int i = 0; isMatch && (i < route.length); i++) {
				if (route[i].startsWith("{") && route[i].endsWith("}")) {
					isMatch = !requested[i].isEmpty();
				} else if (route[i].equals(requested[i])) {
					fixed++;
				} else {
					isMatch = false;
				}
			}
			if (isMatch && (fixed > mostFixed)) {
				named = endpoint[1];
				mostFixed = fixed;
			}
		}
		return (named != null) ? named : rawPath;
	}

	private static String[] segments(String path) {
		String trimmed = path.startsWith("/") ? path.substring(1) : path;
		if (trimmed.endsWith("/")) {
			trimmed = trimmed.substring(0, trimmed.length() - 1);
		}
		return trimmed.split("/", -1);
	}

	/**
	 * Obtains the cookies of a request, by name.
	 */
	private static Map<String, String> cookies(JsonNode event) {
		Map<String, String> cookies = new HashMap<>();
		for (JsonNode cookie : event.path("cookies")) {
			String value = cookie.asString("");
			int equals = value.indexOf('=');
			if (equals > 0) {
				cookies.putIfAbsent(value.substring(0, equals).strip(), value.substring(equals + 1).strip());
			}
		}
		return cookies;
	}

	/**
	 * Obtains the status a response is answered with, as the function URL
	 * answers it.
	 */
	private static int status(JsonNode response) {
		if (response.has("errorType") || response.has("errorMessage")) {
			return 502;
		}
		return response.has("statusCode") ? response.path("statusCode").asInt(200) : 200;
	}

	/*
	 * ===================== FunctionInvoker =====================
	 */

	@Override
	public String invoke(String event) throws IOException, InterruptedException {
		JsonNode request = mapper.readTree(event);
		if (!request.has("requestContext")) {
			return this.function.invoke(event); // work on a schedule, so no one's request
		}
		String method = request.path("requestContext").path("http").path("method").asString("")
				.toUpperCase(Locale.ROOT);
		String path = this.name(method, request.path("rawPath").asString("/"));

		// Who made it, before the application answers, as a sign out ends the session
		SessionLookupType.SignedIn user;
		try {
			user = this.sessions.signedIn(cookies(request)).orElse(null);
		} catch (InterruptedException ex) {
			throw ex;
		} catch (Exception ex) {
			throw new IOException("Could not look up who made the request: " + ex.getMessage(), ex);
		}

		// Answered
		String answer;
		try {
			answer = this.function.invoke(event);
		} catch (IOException | InterruptedException | RuntimeException ex) {
			this.record(method, path, 502, user);
			throw ex;
		}
		int status;
		try {
			status = status(mapper.readTree(answer));
		} catch (RuntimeException ex) {
			status = 502;
		}
		this.record(method, path, status, user);
		return answer;
	}

	/**
	 * Adds a request to the file.
	 */
	private void record(String method, String path, int status, SessionLookupType.SignedIn user) throws IOException {
		ObjectNode line = mapper.createObjectNode();
		line.put("time", this.clock.instant().toString());
		line.put("method", method);
		line.put("path", path);
		line.put("status", status);
		if (user != null) {
			line.put("user", user.user());
			user.groups().forEach(line.putArray("groups")::add);
		}
		synchronized (this) {
			Files.createDirectories(this.file.toAbsolutePath().getParent());
			Files.writeString(this.file, line.toString() + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
					StandardOpenOption.APPEND);
		}
	}

}
