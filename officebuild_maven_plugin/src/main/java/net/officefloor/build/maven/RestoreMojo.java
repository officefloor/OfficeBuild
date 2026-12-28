package net.officefloor.build.maven;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.build.deployer.AwsAccess;
import net.officefloor.build.deployer.CodePush;
import net.officefloor.build.deployer.Deployer;
import net.officefloor.build.deployer.Operations;
import net.officefloor.cloud.cloudformation.AfterDeploymentAsk;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Restores what <code>officebuild:save</code> saved into an account where
 * the application is not deployed, as a release goes live: the code's
 * repository with every branch saved, the secrets the person gave, asked for
 * again, the release pipeline, then a run of it deploying
 * {@link #MAIN_BRANCH}, then each part's data.
 * <p>
 * {@link #MAIN_BRANCH} is deployed, as it only ever holds what went live, and
 * what a failed release left applied to the database that is live. Each
 * secret's value is in the environment, as <code>officebuild:deploy</code>
 * reads it, and each answer, such as a restored user's password, in the
 * variable an {@link AfterDeploymentAsk} of its name reads.
 * <p>
 * For the end to end tests for now. Answers one line starting
 * {@link #ANSWER_LINE}, with its <code>status</code>: <code>restored</code>,
 * <code>secrets_needed</code> with the <code>needs</code>,
 * <code>deploy_failed</code> with the <code>run</code>,
 * <code>not_connected</code> or <code>failed</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "restore", threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class RestoreMojo extends AbstractMojo {

	/**
	 * Start of the line answering the outcome.
	 */
	public static final String ANSWER_LINE = "OFFICEBUILD_RESTORE ";

	/**
	 * Branch deployed.
	 */
	public static final String MAIN_BRANCH = "main";

	/**
	 * Longest the run of the release pipeline may take.
	 */
	private static final Duration RUN_TIMEOUT = Duration.ofMinutes(30);

	@Parameter(property = "officebuild.components", required = true)
	List<File> components;

	@Parameter(property = "officebuild.environment", defaultValue = "production")
	String environment;

	@Parameter(property = "officebuild.outputDirectory")
	File outputDirectory;

	@Parameter(property = "officebuild.application", required = true)
	String application;

	@Parameter(property = "officebuild.region", required = true)
	String region;

	@Parameter(property = "officebuild.profile")
	String profile;

	@Parameter(property = "officebuild.emulatorPort")
	Integer emulatorPort;

	@Parameter(property = "officebuild.version", defaultValue = "${plugin.version}")
	String officebuildVersion;

	@Parameter(property = "officebuild.imageRepository")
	String imageRepository;

	@Parameter(property = "officebuild.pipelineEndpoint")
	String pipelineEndpoint;

	@Parameter(property = "officebuild.saved", required = true)
	File saved;

	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

	AwsAccess access;

	Function<String, String> environmentVariables = System::getenv;

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * Obtains the environment variable giving an answer of a name.
	 *
	 * @param name Name of the answer.
	 * @return Environment variable.
	 */
	public static String answerVariable(String name) {
		return AfterDeploymentAsk.VARIABLE_PREFIX + name.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT);
	}

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Assembly.checkEnvironment(this.environment);
		Path base = this.baseDirectory.toPath().toAbsolutePath().normalize();
		Path deployment = (this.outputDirectory != null) ? this.outputDirectory.toPath()
				: Assembly.defaultDirectory(base, this.environment);
		AwsAccess access = (this.access != null) ? this.access
				: Access.of(this.emulatorPort, this.profile, getLog()::info);
		Path saved = this.saved.toPath().toAbsolutePath();

		// What was just built, as deployed
		new Assembly(this.components, base, deployment, getLog());

		// Signed in, before anything is changed
		try {
			access.getCredentials().resolveCredentials();
		} catch (RuntimeException ex) {
			SaveMojo.fail(this, ANSWER_LINE, "not_connected", "Not signed in to AWS. Connect to AWS, then try again");
		}

		Map<String, Object> answer = new LinkedHashMap<>();
		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			Deployer deployer = new Deployer(new Deployer.Configuration(deployment, this.application,
					Region.of(this.region), access).progress(getLog()::info)
					.pipelineEndpoint(((this.pipelineEndpoint == null) || this.pipelineEndpoint.isBlank()) ? null
							: java.net.URI.create(this.pipelineEndpoint.strip())));
			Deployer.Saved state = Deployer.saved(saved);

			// The secrets asked for again, before anything is changed
			Map<String, String> secrets = new LinkedHashMap<>();
			List<String> needs = new ArrayList<>();
			for (String name : Deployer.savedSecrets(saved)) {
				String value = this.environmentVariables.apply(DeployMojo.secretVariable(name));
				if ((value == null) || value.isEmpty()) {
					needs.add(name);
				} else {
					secrets.put(name, value);
				}
			}
			if (!needs.isEmpty()) {
				answer.put("status", "secrets_needed");
				answer.put("needs", needs);
				answer.put("message", "Give the secrets again: " + String.join(", ", needs));
				getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
				throw new MojoFailureException("Give the secrets again: " + String.join(", ", needs));
			}

			// The code, then the pipeline deploying main, as a release does
			boolean isCode = deployer.restoreCode(saved);
			if (!secrets.isEmpty()) {
				deployer.provideSecrets(secrets);
			}
			if (isCode && state.isOperations()) {
				deployer.ensureOperations(this.officebuildVersion, this.imageRepository);
			}
			if (isCode && state.isDeployed()) {
				String commit = CodePush.bundleHead(saved.resolve(Deployer.CODE_BUNDLE), MAIN_BRANCH);
				if (commit == null) {
					throw new IllegalStateException("The saved code has no " + MAIN_BRANCH + " to deploy");
				}
				deployer.startRun(commit);
				Operations.Run run = deployer.awaitRun(commit, RUN_TIMEOUT);
				if (run != Operations.Run.succeeded) {
					answer.put("status", "deploy_failed");
					answer.put("run", run.name());
					answer.put("message", "Deploying " + MAIN_BRANCH + " ended " + run.name());
					getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
					throw new MojoFailureException("Deploying " + MAIN_BRANCH + " ended " + run.name());
				}

				// Then each part's data, into what was just deployed
				deployer.restoreData(saved,
						(name) -> Optional.ofNullable(this.environmentVariables.apply(answerVariable(name))));
			}
		} catch (MojoFailureException ex) {
			throw ex;
		} catch (Exception ex) {
			SaveMojo.fail(this, ANSWER_LINE, "failed", "Failed to restore " + this.application + ": " + ex.getMessage());
			return;
		} finally {
			thread.setContextClassLoader(previous);
		}
		answer.put("status", "restored");
		getLog().info(ANSWER_LINE + mapper.writeValueAsString(answer));
	}

}
