package net.officefloor.build.run;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Function standing in for an application, using only the JDK, as Lambda runs
 * it: answers its paths, and writes a usage line as OfficeCloud's
 * <code>UsageEndpoint</code> does.
 *
 * @author Daniel Sagenschneider
 */
public class TestHandler {

	private static final Pattern PATH = Pattern.compile("\"rawPath\"\\s*:\\s*\"([^\"]*)\"");

	/**
	 * Opens, as Lambda's start does, failing if told to.
	 */
	public static void open() {
		if (System.getenv("TEST_FAIL_OPEN") != null) {
			throw new IllegalStateException("Told to fail");
		}
		System.out.println("Opened with table " + System.getenv("TABLE"));
	}

	public void handleRequest(InputStream input, OutputStream output) throws Exception {
		String event = new String(input.readAllBytes(), StandardCharsets.UTF_8);
		if (event.contains("officecloudSchedule")) {
			System.out.println("Scheduled " + event);
			if (event.contains("/fails")) {
				throw new IllegalStateException("Told to fail");
			}
			output.write("{\"statusCode\":204}".getBytes(StandardCharsets.UTF_8));
			return;
		}
		Matcher matcher = PATH.matcher(event);
		String path = matcher.find() ? matcher.group(1) : "";
		String body;
		switch (path) {
		case "/api/alive":
			System.out.println("{\"usage\":\"page\",\"visit\":\"visit-1234\",\"path\":\"/orders\"}");
			body = "";
			break;
		case "/api/database":
			body = System.getenv("OFFICECLOUD_DATABASE_LOCAL");
			break;
		case "/api/stand-in":
			java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
			body = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(System.getenv("TEST_STAND_IN")))
					.GET().build(), java.net.http.HttpResponse.BodyHandlers.ofString()).body();
			break;
		case "/api/environment":
			body = System.getenv("AWS_ENDPOINT_URL") + " " + System.getenv("OFFICECLOUD_ORIGIN");
			break;
		default:
			body = "Hello from " + path;
		}
		output.write(("{\"statusCode\":200,\"headers\":{\"content-type\":\"text/plain\"},\"body\":\""
				+ body.replace("\"", "\\\"") + "\"}").getBytes(StandardCharsets.UTF_8));
	}

}
