package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.cloud.awsemulator.AwsEmulatorExtension;
import net.officefloor.cloud.awsemulator.UsesAwsEmulatorTest;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tests the <code>costs</code> goal.
 *
 * @author Daniel Sagenschneider
 */
public class CostsMojoTest {

	@RegisterExtension
	@Order(1)
	static final AwsEmulatorExtension emulator = new AwsEmulatorExtension();

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * Lines of information logged.
	 */
	private final List<String> infos = new ArrayList<>();

	private CostsMojo mojo(Path file, AwsAccess access) {
		CostsMojo mojo = new CostsMojo();
		mojo.costsFile = file.toFile();
		mojo.access = access;
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				CostsMojoTest.this.infos.add(content.toString());
			}
		});
		return mojo;
	}

	private JsonNode answer() {
		String line = this.infos.stream().filter((info) -> info.startsWith(CostsMojo.ANSWER_LINE)).findFirst()
				.orElseThrow();
		return mapper.readTree(line.substring(CostsMojo.ANSWER_LINE.length()));
	}

	@UsesAwsEmulatorTest
	public void keepsTheCosts(@TempDir Path base) throws Exception {
		Path file = base.resolve("settings/costs.json");
		this.mojo(file, access(emulator.getCredentialsProvider())).execute();

		// The emulator signs in as no person of the new sign up, with no Budget made
		JsonNode answer = this.answer();
		assertEquals("no_budget", answer.path("status").asString(), answer.toString());
		assertEquals(answer, mapper.readTree(Files.readString(file)), "Kept as answered");
	}

	@Test
	public void notConnected(@TempDir Path base) {
		Path file = base.resolve("costs.json");
		AwsCredentialsProvider signedOut = () -> {
			throw SdkClientException.create("Session expired");
		};
		assertThrows(MojoFailureException.class, () -> this.mojo(file, access(signedOut)).execute());
		assertEquals("not_connected", this.answer().path("status").asString());
		assertFalse(Files.exists(file), "Nothing kept");
	}

	@UsesAwsEmulatorTest
	public void budgetRefused(@TempDir Path base) {
		Path file = base.resolve("costs.json");
		CostsMojo mojo = this.mojo(file, access(emulator.getCredentialsProvider()));
		mojo.budget = "ten";
		assertThrows(MojoFailureException.class, mojo::execute);
		assertEquals("not_an_amount", this.answer().path("status").asString());
		assertFalse(Files.exists(file), "Nothing kept");
	}

	private static AwsAccess access(AwsCredentialsProvider credentials) {
		return new AwsAccess() {

			@Override
			public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder,
					Region region) {
				return emulator.configure(builder);
			}

			@Override
			public Optional<URI> getEndpoint() {
				return Optional.of(emulator.getEndpoint());
			}

			@Override
			public AwsCredentialsProvider getCredentials() {
				return credentials;
			}
		};
	}

}
