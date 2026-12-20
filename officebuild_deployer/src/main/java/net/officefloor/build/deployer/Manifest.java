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
		 * Resources left out when the application runs locally.
		 */
		final List<String> notRunLocally;

		private Stack(String key, String region, String templateBody, List<Map<String, String>> inputs,
				List<String> parameters, Map<String, String> parameterDefaults, List<String> notRunLocally) {
			this.key = key;
			this.region = region;
			this.templateBody = templateBody;
			this.inputs = inputs;
			this.parameters = parameters;
			this.parameterDefaults = parameterDefaults;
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

		private Secret(String name, CloudFormationTemplate.SecretSource source, String description,
				CloudFormationTemplate.LocalSecret local) {
			this.name = name;
			this.source = source;
			this.description = description;
			this.local = local;
		}
	}

	final List<String> components;

	final List<Stack> stacks;

	final String secretsPath;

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
	@SuppressWarnings("unchecked")
	static Manifest read(Path directory) throws IOException {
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
		return new Manifest(directory, manifest);
	}

	@SuppressWarnings("unchecked")
	private Manifest(Path directory, Map<String, Object> manifest) throws IOException {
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
					List.copyOf((List<String>) entry.getOrDefault("NotRunLocally", List.of()))));
		}
		this.stacks = List.copyOf(stacks);

		// Secrets, never their values
		this.secretsPath = (String) manifest.get("SecretsPath");
		List<Secret> secrets = new ArrayList<>();
		for (Object item : (List<Object>) manifest.getOrDefault("Secrets", List.of())) {
			Map<String, Object> secret = (Map<String, Object>) item;
			Object local = secret.get("Local");
			secrets.add(new Secret((String) secret.get("Name"),
					CloudFormationTemplate.SecretSource.valueOf((String) secret.get("Source")),
					(String) secret.get("Description"),
					(local instanceof String) ? CloudFormationTemplate.LocalSecret.valueOf((String) local) : null));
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
		if (this.secretsPath == null) {
			throw new IllegalStateException("Secret " + name + " is used, but no secrets module gives the path");
		}
		return this.secretsPath.endsWith("/") ? this.secretsPath + name : this.secretsPath + "/" + name;
	}

}
