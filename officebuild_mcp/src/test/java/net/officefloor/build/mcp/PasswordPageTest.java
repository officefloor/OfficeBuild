package net.officefloor.build.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests the {@link PasswordPage}, where the person types a password without it
 * passing through the AI model.
 *
 * @author Daniel Sagenschneider
 */
public class PasswordPageTest {

	private static final String PASSWORD = "a-good-long-password";

	private final HttpClient client = HttpClient.newHttpClient();

	private PasswordPage page;

	@AfterEach
	public void stop() {
		if (this.page != null) {
			this.page.close();
		}
	}

	static HttpResponse<String> post(HttpClient client, URI address, String password, String again)
			throws Exception {
		String form = "password=" + URLEncoder.encode(password, StandardCharsets.UTF_8) + "&again="
				+ URLEncoder.encode(again, StandardCharsets.UTF_8);
		return client.send(HttpRequest.newBuilder(address).header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
	}

	@Test
	public void personTypesPassword() throws Exception {
		this.page = new PasswordPage();
		PasswordPage.Request request = this.page.request("the password of user daniel",
				(password) -> (password.length() < 12) ? "Use at least 12 characters" : null);

		// Only on this machine, behind an unguessable address
		URI address = request.getAddress();
		assertEquals("127.0.0.1", address.getHost());
		assertTrue(address.getPath().matches("/password/[A-Za-z0-9_-]{32}"), address.getPath());

		// The form, locked down
		HttpResponse<String> form = this.client.send(HttpRequest.newBuilder(address).build(),
				HttpResponse.BodyHandlers.ofString());
		assertEquals(200, form.statusCode());
		assertTrue(form.body().contains("the password of user daniel"));
		assertTrue(form.body().contains("type=\"password\" name=\"again\""), "Typed twice");
		assertTrue(form.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'none'"));
		assertEquals("no-store", form.headers().firstValue("Cache-Control").orElse(""));

		// A slip is caught on the page
		assertTrue(post(this.client, address, PASSWORD, "different-password").body().contains("They differ"));
		assertTrue(post(this.client, address, "short", "short").body().contains("Use at least 12 characters"));
		assertEquals(Optional.empty(), request.getPassword());

		// Set, then the page expires
		HttpResponse<String> done = post(this.client, address, PASSWORD, PASSWORD);
		assertTrue(done.body().contains("Your password is set"));
		assertFalse(done.body().contains(PASSWORD), "Never shown back");
		assertEquals(Optional.of(PASSWORD), request.await(Duration.ofSeconds(1)));
		assertEquals(404, post(this.client, address, "another-password", "another-password").statusCode());
		assertFalse(request.toString().contains(PASSWORD), "Never shown");

		// Forgotten once used
		this.page.forget(request.getId());
		assertEquals(Optional.empty(), this.page.getRequest(request.getId()));
	}

	@Test
	public void unknownAddressRefused() throws Exception {
		this.page = new PasswordPage();
		URI address = this.page.request("anything", null).getAddress();
		URI guessed = URI.create(address.toString().replaceAll("/password/.*", "/password/guessed"));
		assertEquals(404, this.client.send(HttpRequest.newBuilder(guessed).build(), HttpResponse.BodyHandlers.ofString())
				.statusCode());
	}

	@Test
	public void waitingEndsWhenNotTyped() throws Exception {
		this.page = new PasswordPage();
		assertEquals(Optional.empty(), this.page.request("anything", null).await(Duration.ofMillis(50)));
	}

}
