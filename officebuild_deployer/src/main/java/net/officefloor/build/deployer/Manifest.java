package net.officefloor.build.deployer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.officefloor.cloud.cloudformation.AfterDeploymentWork;
import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.Seed;
import net.officefloor.cloud.cloudformation.SessionLookup;
import net.officefloor.cloud.cloudformation.SignIn;
import net.officefloor.cloud.cloudformation.Upload;
import tools.jackson.databind.ObjectMapper;

/**
 * The deployment the key command wrote: its manifest and each stack's
 * template.
 *
 * @author Daniel Sagenschneider
 */
class Manifest {

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * A stack to deploy.
	 */
	static class Stack {

		final String key;

		final String region;

		final String templateBody;

		final List<Map<String, String>> inputs;

		final List<String> parameters;

		final Map<String, String> parameterDefaults;

		/**
		 * Parameters given a random secret, made once and kept by the stack.
		 */
		final List<String> generatedParameters;

		/**
		 * Resources left out when the application runs locally.
		 */
		final List<String> notRunLocally;

		private Stack(String key, String region, String templateBody, List<Map<String, String>> inputs,
				List<String> parameters, Map<String, String> parameterDefaults, List<String> generatedParameters,
				List<String> notRunLocally) {
			this.key = key;
			this.region = region;
			this.templateBody = templateBody;
			this.inputs = inputs;
			this.parameters = parameters;
			this.parameterDefaults = parameterDefaults;
			this.generatedParameters = generatedParameters;
			this.notRunLocally = notRunLocally;
		}

		boolean isMain() {
			return CloudFormationTemplate.MAIN_STACK.equals(this.key);
		}
	}

	/**
	 * A secret the application needs.
	 */
	static class Secret {

		final String name;

		final CloudFormationTemplate.SecretSource source;

		final String description;

		/**
		 * How a made up value is made for running locally, or <code>null</code>.
		 */
		final CloudFormationTemplate.LocalSecret local;

		/**
		 * Components declaring it: the first provides it, the rest reuse it.
		 */
		final List<String> components;

		private Secret(String name, CloudFormationTemplate.SecretSource source, String description,
				CloudFormationTemplate.LocalSecret local, List<String> components) {
			this.name = name;
			this.source = source;
			this.description = description;
			this.local = local;
			this.components = components;
		}
	}

	final List<String> components;

	final List<Stack> stacks;

	final String secretsPath;

	/**
	 * Name of the application, filled in where its secrets are kept.
	 */
	private final String application;

	final List<Secret> secrets;

	final List<AfterDeploymentWork> afterDeployments;

	final List<Upload> uploads;

	/**
	 * Seed data loaded when the application runs locally.
	 */
	final List<Seed> seeds;

	/**
	 * Where sessions are looked in when run locally.
	 */
	final List<SessionLookup> sessionLookups;

	/**
	 * Where a person signs in with a user name and password, when run locally.
	 */
	final List<SignIn> signIns;

	/**
	 * Path of each piece of work on a schedule, with how often. Its stacks hold a
	 * rule for each, which are not run locally, so a timer calls them there.
	 */
	final Map<String, java.time.Duration> schedules;

	final List<net.officefloor.cloud.cloudformation.LocalStandIn> localStandIns;

	/**
	 * Ways an administrator of the live application is made.
	 */
	final List<net.officefloor.cloud.cloudformation.AdministratorWay> administratorWays;

	/**
	 * Reads the deployment.
	 *
	 * @param directory Directory the key command wrote to.
	 * @return {@link Manifest}.
	 * @throws IOException If fails to read.
	 */
	static Manifest read(Path directory) throws IOException {
		return read(directory, null);
	}

	/**
	 * Reads the deployment of an application, its name filled in where its
	 * secrets are kept.
	 *
	 * @param directory   Directory the key command wrote to.
	 * @param application Name of the application, or <code>null</code> when
	 *                    no secret is named.
	 * @return {@link Manifest}.
	 * @throws IOException If fails to read.
	 */
	@SuppressWarnings("unchecked")
	static Manifest read(Path directory, String application) throws IOException {
		Path file = directory.resolve(ApplicationAssembly.MANIFEST_FILE);
		if (!Files.isRegularFile(file)) {
			throw new IOException("No deployment at " + directory + ". Run the key command, officebuild:assemble, first");
		}
		Map<String, Object> manifest = mapper.readValue(Files.readString(file), Map.class);
		if (!ApplicationAssembly.MANIFEST_FORMAT.equals(manifest.get("Format"))) {
			throw new IOException(file + " is not an OfficeBuild deployment");
		}
		if (!Integer.valueOf(ApplicationAssembly.MANIFEST_VERSION).equals(manifest.get("Version"))) {
			throw new IOException(
					file + " is version " + manifest.get("Version") + ", which this OfficeBuild cannot deploy");
		}
		return new Manifest(directory, manifest, application);
	}

	@SuppressWarnings("unchecked")
	private Manifest(Path directory, Map<String, Object> manifest, String application) throws IOException {
		this.application = application;
		this.components = List.copyOf((List<String>) manifest.getOrDefault("Components", List.of()));

		// Stacks, in the order to deploy
		List<Stack> stacks = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("Stacks", List.of())) {
			Map<String, Object> entry = (Map<String, Object>) item;
			String body = Files.readString(directory.resolve((String) entry.get("Template")));
			Map<String, String> defaults = new LinkedHashMap<>();
			Map<String, Object> template = mapper.readValue(body, Map.class);
			for (Map.Entry<String, Object> parameter : ((Map<String, Object>) template.getOrDefault("Parameters",
					Map.of())).entrySet()) {
				Object defaultValue = ((Map<String, Object>) parameter.getValue()).get("Default");
				if (defaultValue != null) {
					defaults.put(parameter.getKey(), String.valueOf(defaultValue));
				}
			}
			List<Map<String, String>> inputs = new ArrayList<>();
			for (Object input : (List<Object>) entry.getOrDefault("Inputs", List.of())) {
				inputs.add(Map.copyOf((Map<String, String>) input));
			}
			stacks.add(new Stack((String) entry.get("Stack"), (String) entry.get("Region"), body, List.copyOf(inputs),
					List.copyOf((List<String>) entry.getOrDefault("Parameters", List.of())), Map.copyOf(defaults),
					List.copyOf((List<String>) entry.getOrDefault("GeneratedParameters", List.of())),
					List.copyOf((List<String>) entry.getOrDefault("NotRunLocally", List.of()))));
		}
		this.stacks = List.copyOf(stacks);

		// Secrets, never their values
		this.secretsPath = (String) manifest.get("SecretsPath");
		List<Secret> secrets = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("Secrets", List.of())) {
			Map<String, Object> secret = (Map<String, Object>) item;
			Object local = secret.get("Local");
			Object components = secret.get("Components");
			secrets.add(new Secret((String) secret.get("Name"),
					CloudFormationTemplate.SecretSource.valueOf((String) secret.get("Source")),
					(String) secret.get("Description"),
					(local instanceof String) ? CloudFormationTemplate.LocalSecret.valueOf((String) local) : null,
					(components instanceof List) ? List.copyOf((List<String>) components) : List.of()));
		}
		this.secrets = List.copyOf(secrets);

		// Work once deployed, and what to upload
		List<AfterDeploymentWork> work = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("AfterDeployments", List.of())) {
			work.add(AfterDeploymentWork.load((Map<String, Object>) item, null));
		}
		this.afterDeployments = List.copyOf(work);
		List<Upload> uploads = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("Uploads", List.of())) {
			uploads.add(Upload.load((Map<String, Object>) item, null));
		}
		this.uploads = List.copyOf(uploads);
		List<Seed> seeds = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("Seeds", List.of())) {
			seeds.add(Seed.load((Map<String, Object>) item, null));
		}
		this.seeds = List.copyOf(seeds);
		List<SessionLookup> lookups = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("SessionLookups", List.of())) {
			lookups.add(SessionLookup.load((Map<String, Object>) item, null));
		}
		this.sessionLookups = List.copyOf(lookups);
		List<SignIn> signIns = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("SignIns", List.of())) {
			signIns.add(SignIn.load((Map<String, Object>) item, null));
		}
		this.signIns = List.copyOf(signIns);
		Map<String, java.time.Duration> schedules = new LinkedHashMap<>();
		for (Object item : (List<Object>) manifest.getOrDefault("Schedules", List.of())) {
			Map<String, Object> schedule = (Map<String, Object>) item;
			schedules.put((String) schedule.get("Path"),
					java.time.Duration.ofMinutes(((Number) schedule.get("Minutes")).longValue()));
		}
		this.schedules = java.util.Collections.unmodifiableMap(schedules);
		List<net.officefloor.cloud.cloudformation.LocalStandIn> standIns = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("LocalStandIns", List.of())) {
			standIns.add(net.officefloor.cloud.cloudformation.LocalStandIn.load((Map<String, Object>) item, null));
		}
		this.localStandIns = List.copyOf(standIns);
		List<net.officefloor.cloud.cloudformation.AdministratorWay> ways = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("AdministratorWays", List.of())) {
			ways.add(net.officefloor.cloud.cloudformation.AdministratorWay.load((Map<String, Object>) item, null));
		}
		this.administratorWays = List.copyOf(ways);
	}

	/**
	 * Obtains the Parameter Store name of a secret.
	 *
	 * @param name Name of the secret.
	 * @return Parameter Store name.
	 */
	String parameterName(String name) {
		return this.secretsPath() + name;
	}

	/**
	 * Obtains the Parameter Store path the secrets are under, with the
	 * application's name filled in.
	 *
	 * @return Path, ending with <code>/</code>.
	 */
	String secretsPath() {
		if (this.secretsPath == null) {
			throw new IllegalStateException("Secrets are used, but no secrets module gives the path");
		}
		if (CloudFormationTemplate.isApplicationSecretsPath(this.secretsPath) && (this.application == null)) {
			throw new IllegalStateException("The application is not named, so its secrets can not be found");
		}
		return CloudFormationTemplate.secretsPath(this.secretsPath,
				(this.application == null) ? "" : this.application);
	}

	/**
	 * Indicates whether the secrets are under the application's own path, so
	 * whatever is under it is the application's alone.
	 *
	 * @return <code>true</code> if the application's own.
	 */
	boolean isOwnSecretsPath() {
		return CloudFormationTemplate.isApplicationSecretsPath(this.secretsPath);
	}

}
