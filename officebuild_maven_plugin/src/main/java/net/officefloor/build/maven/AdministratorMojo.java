package net.officefloor.build.maven;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import net.officefloor.build.deployer.Administrator;
import net.officefloor.build.deployer.AwsAccess;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Makes the person's administrator user, in an AWS account signed in to as its
 * root user, as no role may be taken signed in as root. The user has AWS's
 * <code>AdministratorAccess</code>, and the password the person chose to sign
 * in to the console.
 * <p>
 * The user name and password are given in the environment, as
 * {@link #USERNAME_VARIABLE} and {@link #PASSWORD_VARIABLE}, so the password is
 * never on a command line. It is never logged.
 * <p>
 * Answers one line, <code>OFFICEBUILD_ADMINISTRATOR</code> then JSON, with a
 * fixed status: <code>made</code>, with the <code>account</code> and its
 * console's <code>signIn</code> address, <code>exists</code> when a user of
 * that name is already in the account, <code>weak_password</code> when the
 * account's password policy refused it, or <code>invalid_name</code> when IAM
 * does not allow the user name. Nothing is changed but for <code>made</code>. Failing, the status is
 * <code>not_connected</code> or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "administrator", threadSafe = true)
public class AdministratorMojo extends AbstractMojo {

	/**
	 * Start of the line answering.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_ADMINISTRATOR ";

	/**
	 * Environment variable giving the user name.
	 */
	public static final String USERNAME_VARIABLE = "OFFICEBUILD_ADMINISTRATOR_USERNAME";

	/**
	 * Environment variable giving the password.
	 */
	public static final String PASSWORD_VARIABLE = "OFFICEBUILD_ADMINISTRATOR_PASSWORD";

	/**
	 * What made the user, tagged on it.
	 */
	@Parameter(property = "officebuild.madeBy", defaultValue = "OfficeBuild")
	String madeBy;

	/**
	 * AWS profile signed in with, or AWS's usual credentials when not given.
	 */
	@Parameter(property = "officebuild.profile")
	String profile;

	/**
	 * Port of AWS Emulator to use in place of AWS. AWS when not given.
	 */
	@Parameter(property = "officebuild.emulatorPort")
	Integer emulatorPort;

	/**
	 * Reaches AWS. Given in tests, otherwise from {@link #profile}.
	 */
	AwsAccess access;

	/**
	 * Obtains the environment. Given in tests.
	 */
	Function<String, String> environment = System::getenv;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		String username = this.environment.apply(USERNAME_VARIABLE);
		String password = this.environment.apply(PASSWORD_VARIABLE);
		if ((username == null) || username.isBlank() || (password == null) || password.isEmpty()) {
			this.fail("failed", "Give the user name in " + USERNAME_VARIABLE + " and the password in "
					+ PASSWORD_VARIABLE);
			return;
		}
		if (!Administrator.isAllowedName(username.strip())) {
			this.answer(Map.of("status", Administrator.INVALID_NAME));
			return;
		}
		AwsAccess access = (this.access != null) ? this.access
				: Access.of(this.emulatorPort, this.profile, getLog()::info);

		// Signed in, before anything is made
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			this.fail("not_connected", "Not signed in to AWS. Connect to AWS, then try again");
			return;
		}

		Administrator.Made made;
		try {
			getLog().info("Making the administrator " + username.strip());
			made = Administrator.make(access, username.strip(), password, this.madeBy);
		} catch (Exception ex) {
			// The SDK's message never holds the password
			this.fail("failed", "Failed to make the administrator " + username.strip() + ": " + ex.getMessage());
			return;
		}
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", made.status());
		if (made.account() != null) {
			answer.put("account", made.account());
			answer.put("signIn", made.signIn());
		}
		this.answer(answer);
	}

	/**
	 * Answers the line.
	 */
	private void answer(Map<String, Object> answer) {
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
	}

	/**
	 * Fails, answering with the status.
	 */
	private void fail(String status, String message) throws MojoFailureException {
		Map<String, Object> answer = new LinkedHashMap<>();
		answer.put("status", status);
		answer.put("message", message);
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
		throw new MojoFailureException(message);
	}

}
