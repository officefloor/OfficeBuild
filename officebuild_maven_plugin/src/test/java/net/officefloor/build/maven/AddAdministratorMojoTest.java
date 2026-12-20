package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Tests reading what {@link AddAdministratorMojo} is given.
 *
 * @author Daniel Sagenschneider
 */
public class AddAdministratorMojoTest {

	@Test
	public void readsCookiesAsABrowserSendsThem() {
		assertEquals(Map.of("session", "abc=", "theme", "dark"),
				AddAdministratorMojo.cookies("session=abc=; theme=dark; broken"));
		assertEquals(Map.of(), AddAdministratorMojo.cookies(null));
	}

}
