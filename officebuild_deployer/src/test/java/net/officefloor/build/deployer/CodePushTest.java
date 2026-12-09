package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;

/**
 * Tests signing a push to CodeCommit, as <code>git-remote-codecommit</code>
 * does.
 *
 * @author Daniel Sagenschneider
 */
public class CodePushTest {

	private static final URI REPOSITORY = URI
			.create("https://git-codecommit.us-east-1.amazonaws.com/v1/repos/shop");

	@Test
	public void signedAsGitRemoteCodeCommitDoes() {
		// Expected worked out apart, as botocore signs for git-remote-codecommit
		assertEquals("20261209T120000Zd01b030e0184f4843a0adae5c7a1085696ea8696068139ff1a62d547360811ce",
				CodePush.password(REPOSITORY, Region.US_EAST_1,
						AwsBasicCredentials.create("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"),
						Instant.parse("2026-12-09T12:00:00Z")));
	}

	@Test
	public void sessionTokenAfterThePercent() {
		assertEquals("AKIDEXAMPLE", CodePush.username(AwsBasicCredentials.create("AKIDEXAMPLE", "secret")));
		assertEquals("ASIAEXAMPLE%token",
				CodePush.username(AwsSessionCredentials.create("ASIAEXAMPLE", "secret", "token")));
	}

	@Test
	public void secretsNeverOnTheCommandLine() {
		assertTrue(CodePush.CREDENTIAL_HELPER.contains("$" + CodePush.PASSWORD_VARIABLE),
				CodePush.CREDENTIAL_HELPER);
		assertFalse(CodePush.CREDENTIAL_HELPER.contains("wJalr"));
	}

}
