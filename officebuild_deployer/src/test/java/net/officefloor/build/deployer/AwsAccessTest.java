package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.utils.SdkAutoCloseable;

/**
 * Tests {@link AwsAccess}.
 *
 * @author Daniel Sagenschneider
 */
public class AwsAccessTest {

	/**
	 * Made up, for this test alone.
	 */
	private static final String KEY = "MHcCAQEEIE8OVNcqTDZEy+huEgcViCZdRBrm6fuhIOorHnkmoeXJoAoGCCqGSM49"
			+ "AwEHoUQDQgAEhdojhU1Zj9AzhG2isaePxUBl7z6znBTbTZJzdsYxDHLej/HC/uTR"
			+ "SGA/cGG5EUCfHFniiiDpuOcqqKgvYdfn3g==";

	/**
	 * As the provider of a profile, which renews what it gives while open.
	 */
	private static class Renewing implements AwsCredentialsProvider, SdkAutoCloseable {

		private final AwsCredentials credentials = AwsBasicCredentials.create("id", "secret");

		private boolean isClosed = false;

		@Override
		public AwsCredentials resolveCredentials() {
			return this.credentials;
		}

		@Override
		public void close() {
			this.isClosed = true;
		}
	}

	/**
	 * Every client shares the credentials, so closing one must leave them able to
	 * be renewed for the rest of a long deploy.
	 */
	@Test
	public void credentialsOutliveEachClient() {
		Renewing credentials = new Renewing();
		AwsAccess access = AwsAccess.aws(credentials);
		access.configure(StsClient.builder(), Region.US_EAST_1).build().close();
		assertFalse(credentials.isClosed, "Closed with the client");
		assertSame(credentials.credentials, access.getCredentials().resolveCredentials());
	}

	/**
	 * Signed in by <code>aws login</code>, whose credentials last minutes, so are
	 * renewed through a deploy. Each renewal uses up what the next needs, so one
	 * failing part way also signs the person out.
	 */
	@Test
	public void signInRenewedAsDeploys(@TempDir Path directory) throws Exception {
		String session = "arn:aws:iam::111111111111:user/made-up";
		AtomicInteger renewals = new AtomicInteger();
		HttpServer signIn = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		signIn.createContext("/", (exchange) -> {
			exchange.getRequestBody().readAllBytes();
			int renewal = renewals.incrementAndGet();

			// Lasts so short a time that it is renewed again a second later
			byte[] answer = ("{\"accessToken\":{\"accessKeyId\":\"renewed-" + renewal
					+ "\",\"secretAccessKey\":\"secret\",\"sessionToken\":\"token\"},\"tokenType\":\"aws_sigv4\","
					+ "\"expiresIn\":61,\"refreshToken\":\"refresh-" + renewal + "\"}").getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.getResponseHeaders().add("Set-Cookie", "name=value; Path=/; Secure"); // as AWS does
			exchange.sendResponseHeaders(200, answer.length);
			exchange.getResponseBody().write(answer);
			exchange.close();
		});
		signIn.start();

		// As aws login leaves it, about to run out
		String key = "-----BEGIN EC PRIVATE KEY-----\\n" + KEY + "\\n-----END EC PRIVATE KEY-----\\n";
		Path config = Files.writeString(directory.resolve("config"),
				"[profile made-up]\nregion = us-east-1\nlogin_session = " + session + "\n");
		Path cached = directory.resolve(HexFormat.of().formatHex(
				MessageDigest.getInstance("SHA-256").digest(session.getBytes(StandardCharsets.UTF_8))) + ".json");
		Files.writeString(cached, "{\"accessToken\":{\"accessKeyId\":\"first\",\"secretAccessKey\":\"secret\","
				+ "\"sessionToken\":\"token\",\"accountId\":\"111111111111\",\"expiresAt\":\""
				+ Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.SECONDS) + "\"},\"tokenType\":\"aws_sigv4\","
				+ "\"clientId\":\"client\",\"refreshToken\":\"refresh-0\",\"idToken\":\"id\",\"signInRegion\":"
				+ "\"us-east-1\",\"dpopKey\":\"" + key + "\"}");

		Map<String, String> settings = Map.of("aws.configFile", config.toString(), "aws.loginCacheDirectory",
				directory.toString(), "aws.endpointUrlSignin", "http://127.0.0.1:" + signIn.getAddress().getPort());
		settings.forEach(System::setProperty);
		try {
			AwsAccess access = AwsAccess.aws("made-up");
			for (int i = 1; i <= 3; i++) {
				assertEquals("renewed-" + i, access.getCredentials().resolveCredentials().accessKeyId());
				assertTrue(Files.readString(cached).contains("refresh-" + i), "Kept for the next");
				access.configure(StsClient.builder(), Region.US_EAST_1).build().close();
				Thread.sleep(1500);
			}
		} finally {
			settings.keySet().forEach(System::clearProperty);
			signIn.stop(0);
		}
	}
}
