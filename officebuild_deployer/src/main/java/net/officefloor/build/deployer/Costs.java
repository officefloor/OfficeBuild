package net.officefloor.build.deployer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Reads the account's costs, as AWS gives them.
 * <p>
 * An account from AWS's new sign up keeps its costs on AWS's Billing page,
 * above the account, where nothing inside the account may read them. Its
 * person signs in as <code>AccountFullAccessRole</code>. So its costs answer
 * {@link #BILLING_PAGE}, with the page's address, for the person to look
 * there. Asking who is signed in needs no rights and costs nothing.
 * <p>
 * The costs of any other account are not read yet, so answer
 * {@link #NOT_READ}.
 *
 * @author Daniel Sagenschneider
 */
public final class Costs {

	/**
	 * Status of the costs kept on AWS's Billing page.
	 */
	public static final String BILLING_PAGE = "billing_page";

	/**
	 * Status of the costs not read.
	 */
	public static final String NOT_READ = "not_read";

	/**
	 * Address of AWS's Billing page of an account from the new sign up.
	 */
	public static final String BILLING_PAGE_ADDRESS = "https://settings.aws.com/billing";

	/**
	 * Indicates whether who signed in is the person of an account from AWS's new
	 * sign up.
	 *
	 * @param principal Who signed in, as an ARN.
	 * @return <code>true</code> if from the new sign up.
	 */
	public static boolean isNewSignUp(String principal) {
		return (principal != null)
				&& principal.matches("arn:aws[\\w-]*:sts::\\d{12}:assumed-role/AccountFullAccessRole/[^/]+");
	}

	/**
	 * Reads the costs.
	 *
	 * @param access {@link AwsAccess}.
	 * @param now    Time read.
	 * @return Costs, with <code>status</code>.
	 */
	public static Map<String, Object> read(AwsAccess access, Instant now) {
		String principal;
		try (StsClient sts = access.configure(StsClient.builder(), Region.US_EAST_1).build()) {
			principal = sts.getCallerIdentity().arn();
		}
		return of(principal, now);
	}

	/**
	 * Obtains the costs of who signed in, as when who signed in is already
	 * known, such as from the sign in itself.
	 *
	 * @param principal Who signed in, as an ARN.
	 * @param now       Time read.
	 * @return Costs, with <code>status</code>.
	 */
	public static Map<String, Object> of(String principal, Instant now) {
		Map<String, Object> costs = new LinkedHashMap<>();
		if (isNewSignUp(principal)) {
			costs.put("status", BILLING_PAGE);
			costs.put("address", BILLING_PAGE_ADDRESS);
		} else {
			costs.put("status", NOT_READ);
		}
		costs.put("read", now.toString());
		return costs;
	}

	/**
	 * Keeps the costs in a file, written whole, so a reader never sees half.
	 *
	 * @param file  File.
	 * @param costs Costs.
	 * @throws IOException If fails to write.
	 */
	public static void keep(Path file, Map<String, Object> costs) throws IOException {
		Path absolute = file.toAbsolutePath();
		Files.createDirectories(absolute.getParent());
		Path written = Files.createTempFile(absolute.getParent(), "costs", ".json");
		try {
			Files.writeString(written, mapper.writeValueAsString(costs));
			Files.move(written, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} finally {
			Files.deleteIfExists(written);
		}
	}

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * All static.
	 */
	private Costs() {
	}

}
