package net.officefloor.build.deployer;

import java.net.URI;
import java.nio.file.Path;
import java.util.Optional;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;

/**
 * How the deployer reaches AWS: real AWS with credentials, or AWS Emulator.
 *
 * @author Daniel Sagenschneider
 */
public interface AwsAccess {

	/**
	 * Configures a client for a Region.
	 *
	 * @param <B>     Builder type.
	 * @param <C>     Client type.
	 * @param builder Builder of the client.
	 * @param region  Region the client is for.
	 * @return The builder.
	 */
	<B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder, Region region);

	/**
	 * Obtains the endpoint other than AWS, such as AWS Emulator.
	 *
	 * @return Endpoint, or empty for AWS.
	 */
	Optional<URI> getEndpoint();

	/**
	 * Obtains the credentials, to sign what no client sends, such as a push to
	 * CodeCommit.
	 *
	 * @return Credentials.
	 */
	AwsCredentialsProvider getCredentials();

	/**
	 * Obtains the certificate to trust beyond the system's, such as AWS
	 * Emulator's, for what no client sends, such as a push to CodeCommit.
	 *
	 * @return Certificate file, or empty for only the system's.
	 */
	default Optional<Path> getCertificate() {
		return Optional.empty();
	}

	/**
	 * Real AWS, with the given credentials.
	 *
	 * @param credentials {@link AwsCredentialsProvider}.
	 * @return {@link AwsAccess}.
	 */
	static AwsAccess aws(AwsCredentialsProvider credentials) {

		// Closing a client closes its credentials, if they can be. These are shared by
		// every client, and renewed through a long deploy, so none is given that
		AwsCredentialsProvider shared = () -> credentials.resolveCredentials();
		return new AwsAccess() {

			@Override
			public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder,
					Region region) {
				builder.region(region).credentialsProvider(shared)
						.httpClientBuilder(UrlConnectionHttpClient.builder());
				return builder;
			}

			@Override
			public Optional<URI> getEndpoint() {
				return Optional.empty();
			}

			@Override
			public AwsCredentialsProvider getCredentials() {
				return credentials;
			}
		};
	}

	/**
	 * Real AWS, signed in through a profile, such as one set up by
	 * <code>aws configure sso</code>, or AWS's usual credentials when no profile
	 * is named.
	 *
	 * @param profile Profile name, or <code>null</code> for AWS's usual
	 *                credentials.
	 * @return {@link AwsAccess}.
	 */
	static AwsAccess aws(String profile) {
		return aws(((profile == null) || profile.isBlank()) ? DefaultCredentialsProvider.builder().build()
				: ProfileCredentialsProvider.builder().profileName(profile).build());
	}

}
