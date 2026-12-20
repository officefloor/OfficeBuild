package net.officefloor.build.maven;

import java.net.URLClassLoader;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.build.deployer.Deployer;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Makes an administrator of the live application by one of its ways, as
 * <code>sign-in-ways</code> lists them. For OfficeAssistant's page, never the
 * AI, as what is given is never the AI's to see.
 * <p>
 * The answers to the way's fields are given in the environment variable
 * {@link #ANSWERS_VARIABLE}, as a JSON object, and the cookies of the live
 * application in the web window in {@link #COOKIES_VARIABLE}, as a browser
 * sends them, so neither is on a command line. The person signed in is found
 * by their session, only read. Neither is ever logged.
 * <p>
 * Answers <code>added</code>, <code>not_signed_in</code> when no one is signed
 * in to the live application in the web window, <code>not_valid</code>, with
 * why in plain words, <code>no_such_way</code>, <code>not_deployed</code>,
 * <code>not_connected</code> or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "add-administrator", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class AddAdministratorMojo extends AbstractAwsComponentMojo {

	/**
	 * Environment variable giving the answers to the way's fields.
	 */
	public static final String ANSWERS_VARIABLE = "OFFICEBUILD_ADMINISTRATOR_ANSWERS";

	/**
	 * Environment variable giving the cookies of the live application.
	 */
	public static final String COOKIES_VARIABLE = "OFFICEBUILD_COOKIES";

	/**
	 * Status once made.
	 */
	public static final String ADDED = "added";

	/**
	 * Status when an answer is not valid.
	 */
	public static final String NOT_VALID = "not_valid";

	/**
	 * Status when the application has no such way.
	 */
	public static final String NO_SUCH_WAY = Deployer.AdministratorMade.no_such_way.name();

	/**
	 * Id of the way.
	 */
	@Parameter(property = "officebuild.way", required = true)
	String way;

	/**
	 * Obtains an environment variable. Given in tests.
	 */
	Function<String, String> environmentVariables = System::getenv;

	@Override
	protected boolean isNameRequired() {
		return false;
	}

	@Override
	@SuppressWarnings("unchecked")
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		answer.put("way", this.way);
		String given = this.environmentVariables.apply(ANSWERS_VARIABLE);
		Map<String, String> answers = new HashMap<>();
		if ((given != null) && !given.isBlank()) {
			Map<String, Object> read;
			try {
				read = new ObjectMapper().readValue(given, Map.class);
			} catch (RuntimeException ex) {
				answer.put("message", "The answers are not a JSON object");
				return NOT_VALID;
			}
			read.forEach((name, value) -> answers.put(name, String.valueOf(value)));
		}
		Map<String, String> cookies = cookies(this.environmentVariables.apply(COOKIES_VARIABLE));

		// Made by the way's own work, in the application's modules
		Deployer deployer = this.deployer();
		Deployer.AdministratorMade made;
		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			made = deployer.addAdministrator(this.way, answers, cookies);
		} catch (IllegalArgumentException ex) {
			answer.put("message", ex.getMessage());
			return NOT_VALID;
		} finally {
			thread.setContextClassLoader(previous);
		}
		switch (made) {
		case not_signed_in:
			answer.put("message", "No one is signed in to " + this.application
					+ " in the web window. Sign in there, then try again");
			break;
		case no_such_way:
			answer.put("message", this.application + " has no way " + this.way + " of making an administrator");
			break;
		case not_deployed:
			answer.put("message", this.application + " is not live. Release it first");
			break;
		default:
			break;
		}
		return made.name();
	}

	/**
	 * Reads cookies as a browser sends them, <code>name=value; name=value</code>.
	 *
	 * @param header Cookies, or <code>null</code>.
	 * @return Value by name.
	 */
	static Map<String, String> cookies(String header) {
		Map<String, String> cookies = new HashMap<>();
		if (header == null) {
			return cookies;
		}
		for (String pair : header.split(";")) {
			int split = pair.indexOf('=');
			if (split > 0) {
				cookies.put(pair.substring(0, split).trim(), pair.substring(split + 1).trim());
			}
		}
		return cookies;
	}

}
