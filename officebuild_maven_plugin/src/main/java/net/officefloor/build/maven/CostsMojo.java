package net.officefloor.build.maven;

import java.io.File;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

import net.officefloor.build.deployer.AccountBudget;
import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.Costs;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Reads the account's costs, as AWS gives them, and keeps them in a file, so
 * the MCP server's <code>costs</code> reads them there and AWS is asked no
 * more. The costs are the whole account's, so no project is needed.
 * <p>
 * Sign in fully, as who signed in says which sign up made the account, which
 * a narrow role taken from it hides.
 * <p>
 * Answers one line, <code>OFFICEBUILD_COSTS</code> then JSON, with a fixed
 * status: <code>billing_page</code>, with the <code>address</code> of AWS's
 * Billing page, for an account from AWS's new sign up, <code>read</code>, with
 * the figures of the account's Budget, <code>no_budget</code> when it has none,
 * or <code>not_read</code>. Failing, the status is <code>not_connected</code>
 * or <code>failed</code>, and nothing is kept.
 * <p>
 * Given <code>officebuild.budget</code>, it first sets the account's Budget, as
 * {@link AccountBudget#set}. Refused, the status is
 * <code>not_an_amount</code>, <code>not_an_email</code> or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "costs", threadSafe = true, requiresProject = false)
public class CostsMojo extends AbstractMojo {

	/**
	 * Start of the line answering the costs.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_COSTS ";

	/**
	 * File keeping the costs read.
	 */
	@Parameter(property = "officebuild.costsFile", defaultValue = "${user.home}/.officebuild/costs.json")
	File costsFile;

	/**
	 * Profile to sign in to AWS with. AWS's usual credentials when not given.
	 */
	@Parameter(property = "officebuild.profile")
	String profile;

	/**
	 * Dollars a month to set the account's Budget to. Not changed when not given.
	 */
	@Parameter(property = "officebuild.budget")
	String budget;

	/**
	 * Where AWS emails about the Budget. Needed to make it, and otherwise kept
	 * when not given.
	 */
	@Parameter(property = "officebuild.budgetEmail")
	String budgetEmail;

	@Parameter(property = "officebuild.emulatorPort")
	Integer emulatorPort;

	/**
	 * {@link AwsAccess}, given by tests.
	 */
	AwsAccess access;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		AwsAccess access = (this.access != null) ? this.access
				: Access.of(this.emulatorPort, this.profile, getLog()::info);

		// Signed in, before anything is read
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			this.fail("not_connected", "Not signed in to AWS. Connect to AWS, then try again");
		}

		// The Budget set first, so what is read is of it
		if (this.budget != null) {
			String status;
			try {
				status = String.valueOf(
						Costs.setBudget(access, this.budget, this.budgetEmail, Instant.now()).get("status"));
			} catch (RuntimeException ex) {
				status = AccountBudget.FAILED;
			}
			if (!AccountBudget.SET.equals(status)) {
				this.fail(status, "The Budget was not set: " + status);
			}
		}

		// Read, then kept whole, so a reader never sees half
		Map<String, Object> costs;
		try {
			costs = Costs.read(access, Instant.now());
			Costs.keep(this.costsFile.toPath(), costs);
		} catch (Exception ex) {
			this.fail("failed", "Failed to read the costs: " + ex.getMessage());
			return;
		}
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(costs));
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
