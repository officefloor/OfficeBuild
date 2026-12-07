package net.officefloor.build.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.cloudformation.SessionLookupType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tests the {@link RequestRecorder}, with a stand in for the function.
 *
 * @author Daniel Sagenschneider
 */
public class RequestRecorderTest {

	private static final ObjectMapper mapper = new ObjectMapper();

	private static final List<String> ENDPOINTS = List.of("GET /api/orders", "GET /api/orders/{id}",
			"GET /api/orders/latest", "POST /api/orders");

	private static final String SESSION = "__Host-officecloud_session";

	private static final SessionLookupType.Sessions NO_SESSIONS = (cookies) -> Optional.empty();

	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-07T10:15:00Z"), ZoneOffset.UTC);

	@TempDir
	Path folder;

	@Test
	public void endpointsFromClassPath() throws Exception {
		Path classes = this.folder.resolve("classes");
		Path api = classes.resolve("officefloor/rest/api/orders");
		Files.createDirectories(api);
		Files.writeString(api.resolve("{id}.GET.yml"), "");
		Files.writeString(api.resolve("{id}.DELETE.yml"), "");
		Files.writeString(classes.resolve("officefloor/rest/api/orders.POST.yml"), "");
		Files.writeString(api.resolve("README.md"), "");
		assertEquals(List.of("DELETE /api/orders/{id}", "GET /api/orders/{id}", "POST /api/orders"),
				RequestRecorder.endpoints(List.of(classes.toString(), this.folder.resolve("library.jar").toString())));
	}

	@Test
	public void namesPathAsApiDoes() {
		RequestRecorder recorder = new RequestRecorder((event) -> "", this.folder.resolve("requests.jsonl"),
				ENDPOINTS, NO_SESSIONS, CLOCK);
		assertEquals("/api/orders/{id}", recorder.name("GET", "/api/orders/42"));
		assertEquals("/api/orders/latest", recorder.name("GET", "/api/orders/latest"), "Most fixed chosen");
		assertEquals("/api/orders", recorder.name("GET", "/api/orders"));
		assertEquals("/api/orders", recorder.name("POST", "/api/orders/"));
		assertEquals("/api/orders/42", recorder.name("DELETE", "/api/orders/42"), "Not of the API by its method");
		assertEquals("/api/orders/42/items", recorder.name("GET", "/api/orders/42/items"));
		assertEquals("/index.html", recorder.name("GET", "/index.html"));
	}

	@Test
	public void recordsWhoMadeEachRequest() throws Exception {
		List<String> sent = new ArrayList<>();
		Map<String, String> signedIn = new HashMap<>(Map.of("alice-session", "alice"));
		SessionLookupType.Sessions sessions = (cookies) -> Optional.ofNullable(signedIn.get(cookies.get(SESSION)))
				.map((user) -> new SessionLookupType.SignedIn(user, List.of("customer")));
		Path file = this.folder.resolve("requests/requests.jsonl");
		RequestRecorder recorder = new RequestRecorder(function((event) -> {
			sent.add(event.toString());
			String path = event.path("rawPath").asString();
			ObjectNode response = mapper.createObjectNode();
			switch (path) {
			case "/api/auth/logout":
				signedIn.clear(); // session ended as the application answers
				response.put("statusCode", 204);
				break;
			case "/api/fails":
				response.put("errorMessage", "Failed");
				break;
			default:
				response.put("statusCode", event.has("cookies") ? 200 : 401);
			}
			return response;
		}), file, ENDPOINTS, sessions, CLOCK);

		recorder.invoke(event("GET", "/api/orders/42", null));
		recorder.invoke(event("GET", "/api/orders/7", "alice-session"));
		recorder.invoke(event("GET", "/api/orders/7", "forged-session"));
		recorder.invoke(event("POST", "/api/auth/logout", "alice-session"));
		recorder.invoke(event("GET", "/api/orders", "alice-session"));
		recorder.invoke(event("GET", "/api/fails", null));
		assertEquals(6, sent.size(), "Every request passed on");

		List<String> lines = Files.readAllLines(file);
		assertEquals(List.of(
				"{\"time\":\"2026-12-07T10:15:00Z\",\"method\":\"GET\",\"path\":\"/api/orders/{id}\",\"status\":401}",
				"{\"time\":\"2026-12-07T10:15:00Z\",\"method\":\"GET\",\"path\":\"/api/orders/{id}\",\"status\":200,\"user\":\"alice\",\"groups\":[\"customer\"]}",
				"{\"time\":\"2026-12-07T10:15:00Z\",\"method\":\"GET\",\"path\":\"/api/orders/{id}\",\"status\":200}",
				"{\"time\":\"2026-12-07T10:15:00Z\",\"method\":\"POST\",\"path\":\"/api/auth/logout\",\"status\":204,\"user\":\"alice\",\"groups\":[\"customer\"]}",
				"{\"time\":\"2026-12-07T10:15:00Z\",\"method\":\"GET\",\"path\":\"/api/orders\",\"status\":200}",
				"{\"time\":\"2026-12-07T10:15:00Z\",\"method\":\"GET\",\"path\":\"/api/fails\",\"status\":502}"), lines);

		// Never a session, body or header's value
		String recorded = Files.readString(file);
		assertFalse(recorded.contains("session"), recorded);
		assertFalse(recorded.contains("secret"), recorded);
	}

	@Test
	public void recordsFailureToAnswer() throws Exception {
		Path file = this.folder.resolve("requests.jsonl");
		RequestRecorder recorder = new RequestRecorder((event) -> {
			throw new IOException("Stopped");
		}, file, ENDPOINTS, NO_SESSIONS, CLOCK);
		assertThrows(IOException.class, () -> recorder.invoke(event("POST", "/api/orders", null)));
		JsonNode line = mapper.readTree(Files.readString(file));
		assertEquals("/api/orders", line.path("path").asString());
		assertEquals(502, line.path("status").asInt());
		assertTrue(line.path("user").isMissingNode());
	}

	private static net.officefloor.cloud.awsemulator.lambda.FunctionInvoker function(
			Function<JsonNode, JsonNode> answer) {
		return (event) -> answer.apply(mapper.readTree(event)).toString();
	}

	private static String event(String method, String path, String session) {
		ObjectNode event = mapper.createObjectNode();
		event.put("rawPath", path);
		event.put("rawQueryString", "secret=1");
		event.putObject("headers").put("authorization", "secret-header");
		event.putObject("requestContext").putObject("http").put("method", method);
		if (session != null) {
			event.putArray("cookies").add("other=1").add(SESSION + "=" + session);
		}
		event.put("body", "secret-body");
		return event.toString();
	}

}
