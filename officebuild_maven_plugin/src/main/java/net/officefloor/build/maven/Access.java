package net.officefloor.build.maven;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.cloud.awsemulator.AwsEmulator;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;

/**
 * Obtains how a goal reaches AWS: AWS itself, signed in through a profile or
 * AWS's usual credentials, or AWS Emulator on a port given by
 * <code>officebuild.emulatorPort</code>, started if not running, so going live
 * is tried end to end with no AWS account.
 *
 * @author Daniel Sagenschneider
 */
class Access {

	/**
	 * Ports after the emulator's, for resource endpoints such as a DSQL cluster.
	 */
	private static final int LISTENER_PORT_COUNT = 10;

	/**
	 * Longest to wait for the emulator to start.
	 */
	private static final Duration START_TIMEOUT = Duration.ofMinutes(2);

	/**
	 * Obtains the {@link AwsAccess}.
	 *
	 * @param emulatorPort Port of AWS Emulator, or <code>null</code> for AWS.
	 * @param profile      AWS profile, or <code>null</code> for AWS's usual
	 *                     credentials.
	 * @param progress     Receives what is being done.
	 * @return {@link AwsAccess}.
	 * @throws IllegalStateException If fails to start the emulator.
	 */
	static AwsAccess of(Integer emulatorPort, String profile, Consumer<String> progress) {
		if (emulatorPort == null) {
			return AwsAccess.aws(profile);
		}
		AwsEmulator emulator;
		try {
			emulator = AwsEmulator.ensureRunning(AwsEmulator.getConfiguredMode(), emulatorPort, LISTENER_PORT_COUNT,
					null, START_TIMEOUT, progress);
		} catch (Exception ex) {
			throw new IllegalStateException("AWS Emulator could not be started on port " + emulatorPort, ex);
		}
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
				return emulator.getCredentialsProvider();
			}

			@Override
			public java.util.Optional<java.nio.file.Path> getCertificate() {
				return java.util.Optional.of(net.officefloor.cloud.awsemulator.AwsEmulator.getDirectory(emulator.getPort())
						.resolve(net.officefloor.cloud.awsemulator.AwsEmulator.CA_FILE_NAME));
			}
		};
	}

}
