package net.officefloor.build.deployer;

import java.util.regex.Pattern;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.EntityAlreadyExistsException;
import software.amazon.awssdk.services.iam.model.PasswordPolicyViolationException;
import software.amazon.awssdk.services.iam.model.Tag;
import software.amazon.awssdk.services.sts.StsClient;

/**
 * <p>
 * Makes the person's administrator user in an AWS account that has only its
 * root user, as AWS advises, since no role may be taken signed in as root. The
 * user has AWS's <code>AdministratorAccess</code> and a password to sign in to
 * the console, which the person chose. Needs the root user's sign in, used only
 * for this.
 * <p>
 * The password is never written down, logged, nor part of any message.
 *
 * @author Daniel Sagenschneider
 */
public class Administrator {

	/**
	 * AWS's policy giving full access.
	 */
	public static final String ADMINISTRATOR_POLICY = "arn:aws:iam::aws:policy/AdministratorAccess";

	/**
	 * Tag naming what made the user.
	 */
	public static final String MADE_BY_TAG = "officebuild:made-by";

	/**
	 * Status: made.
	 */
	public static final String MADE = "made";

	/**
	 * Status: a user of that name is already in the account, so nothing was
	 * changed.
	 */
	public static final String EXISTS = "exists";

	/**
	 * Status: the account's password policy refused the password.
	 */
	public static final String WEAK_PASSWORD = "weak_password";

	/**
	 * Status: the user name is not one IAM allows.
	 */
	public static final String INVALID_NAME = "invalid_name";

	/**
	 * User names IAM allows.
	 */
	private static final Pattern USER_NAME = Pattern.compile("[\\w+=,.@-]{1,64}");

	/**
	 * Indicates whether IAM allows the user name.
	 *
	 * @param username User name.
	 * @return <code>true</code> if allowed.
	 */
	public static boolean isAllowedName(String username) {
		return (username != null) && USER_NAME.matcher(username).matches();
	}

	/**
	 * What made the administrator.
	 *
	 * @param status  {@link #MADE}, {@link #EXISTS}, {@link #WEAK_PASSWORD} or
	 *                {@link #INVALID_NAME}.
	 * @param account Account, as its 12 digits.
	 * @param signIn  Address of the account's console sign in, for the user.
	 */
	public record Made(String status, String account, String signIn) {
	}

	/**
	 * Makes the administrator user.
	 *
	 * @param access   {@link AwsAccess}, signed in as the account's root user.
	 * @param username User name.
	 * @param password Password the person chose.
	 * @param madeBy   What made it, such as <code>OfficeAssistant</code>.
	 * @return {@link Made}.
	 */
	public static Made make(AwsAccess access, String username, String password, String madeBy) {
		if (!isAllowedName(username)) {
			return new Made(INVALID_NAME, null, null);
		}
		String account;
		try (StsClient sts = access.configure(StsClient.builder(), Region.US_EAST_1).build()) {
			account = sts.getCallerIdentity().account();
		}
		String signIn = "https://" + account + ".signin.aws.amazon.com/console";
		try (IamClient iam = access.configure(IamClient.builder(), Region.AWS_GLOBAL).build()) {
			try {
				iam.createUser((request) -> request.userName(username)
						.tags(Tag.builder().key(MADE_BY_TAG).value(madeBy).build()));
			} catch (EntityAlreadyExistsException ex) {
				return new Made(EXISTS, account, signIn);
			}
			try {
				iam.createLoginProfile(
						(request) -> request.userName(username).password(password).passwordResetRequired(false));
				iam.attachUserPolicy((request) -> request.userName(username).policyArn(ADMINISTRATOR_POLICY));
			} catch (RuntimeException ex) {
				// Nothing half made is kept, so the person may try again with the same name
				removeQuietly(iam, username);
				if (ex instanceof PasswordPolicyViolationException) {
					return new Made(WEAK_PASSWORD, account, signIn);
				}
				throw ex;
			}
		}
		return new Made(MADE, account, signIn);
	}

	/**
	 * Removes the user made, with its password and policy, as far as each was
	 * made.
	 */
	private static void removeQuietly(IamClient iam, String username) {
		try {
			iam.detachUserPolicy((request) -> request.userName(username).policyArn(ADMINISTRATOR_POLICY));
		} catch (RuntimeException ex) {
			// Not attached
		}
		try {
			iam.deleteLoginProfile((request) -> request.userName(username));
		} catch (RuntimeException ex) {
			// No password
		}
		try {
			iam.deleteUser((request) -> request.userName(username));
		} catch (RuntimeException ex) {
			// Left for the person to remove, as the failure says
		}
	}

}
