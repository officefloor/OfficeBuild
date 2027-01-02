package net.officefloor.build.deployer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * A stack as deployed when the application runs locally, on AWS Emulator:
 * without the hosting each part marked as left out locally.
 * <p>
 * The hosting runs by other means locally: the function in a JVM of its own,
 * behind a local function URL that also serves the front end's files. So what
 * the hosting gives the function, its environment and its log group, becomes
 * outputs of the stack, and the paths the distribution sends to the function
 * are kept.
 *
 * @author Daniel Sagenschneider
 */
class LocalStack {

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * Names in a <code>Fn::Sub</code>, other than pseudo parameters.
	 */
	private static final Pattern SUB_NAME = Pattern.compile("\\$\\{([^}!.]+)[^}]*\\}");

	/**
	 * Output giving a value of a function's environment.
	 */
	static final String ENVIRONMENT_OUTPUT = "LocalEnvironment";

	/**
	 * Output giving a function's log group.
	 */
	static final String LOG_GROUP_OUTPUT = "LocalLogGroup";

	/**
	 * A function left out, as it runs in a JVM of its own.
	 */
	static class Function {

		/**
		 * Logical id of the function.
		 */
		final String logicalId;

		/**
		 * Handler, such as <code>package.Class::handleRequest</code>.
		 */
		final String handler;

		/**
		 * Environment variables with fixed values.
		 */
		final Map<String, String> environment = new LinkedHashMap<>();

		/**
		 * Environment variables given by an output of the stack, by output.
		 */
		final Map<String, String> environmentOutputs = new LinkedHashMap<>();

		/**
		 * Output giving the log group, or <code>null</code> if none.
		 */
		String logGroupOutput = null;

		private Function(String logicalId, String handler) {
			this.logicalId = logicalId;
			this.handler = handler;
		}
	}

	/**
	 * Template body to deploy, or <code>null</code> if all of the stack is left
	 * out.
	 */
	final String templateBody;

	/**
	 * Parameters the local template still takes.
	 */
	final Set<String> parameters;

	/**
	 * Functions left out, to run in a JVM of their own.
	 */
	final List<Function> functions;

	/**
	 * Whether a front end's files are served, as the distribution's default.
	 */
	final boolean isFrontEnd;

	/**
	 * Paths the distribution sends to the function, such as <code>/api/</code>.
	 */
	final List<String> functionPaths;

	/**
	 * Takes the hosting out of a stack.
	 *
	 * @param key           Key of the stack, for messages.
	 * @param templateBody  Template of the stack.
	 * @param notRunLocally Resources left out when run locally.
	 * @throws IllegalStateException If what is kept refers to what is left out.
	 */
	@SuppressWarnings("unchecked")
	LocalStack(String key, String templateBody, List<String> notRunLocally) throws IllegalStateException {
		Map<String, Object> template = withoutUnsupported(mapper.readValue(templateBody, Map.class));
		Map<String, Object> resources = (Map<String, Object>) template.getOrDefault("Resources", Map.of());
		Set<String> leftOut = new LinkedHashSet<>(notRunLocally);
		leftOut.retainAll(resources.keySet());

		// Secrets of the hosting, such as the one CloudFront sends the function
		// with each request. Nothing sends it locally, so the function is not given
		// it, as it would refuse every request
		Set<String> hidden = new LinkedHashSet<>();
		for (Map.Entry<String, Object> parameter : ((Map<String, Object>) template.getOrDefault("Parameters",
				Map.of())).entrySet()) {
			if (Boolean.TRUE.equals(((Map<String, Object>) parameter.getValue()).get("NoEcho"))) {
				hidden.add(parameter.getKey());
			}
		}

		// What the hosting gives the function, and where it sends requests
		List<Function> functions = new ArrayList<>();
		Map<String, Object> outputs = new LinkedHashMap<>();
		boolean isFrontEnd = false;
		List<String> functionPaths = new ArrayList<>();
		for (String id : leftOut) {
			Map<String, Object> resource = (Map<String, Object>) resources.get(id);
			Map<String, Object> properties = (Map<String, Object>) resource.getOrDefault("Properties", Map.of());
			switch (String.valueOf(resource.get("Type"))) {
			case "AWS::Lambda::Function":
				Function function = new Function(id, String.valueOf(properties.get("Handler")));
				Map<String, Object> variables = (Map<String, Object>) ((Map<String, Object>) properties
						.getOrDefault("Environment", Map.of())).getOrDefault("Variables", Map.of());
				for (Map.Entry<String, Object> variable : variables.entrySet()) {
					Set<String> secrets = references(variable.getValue(), new LinkedHashSet<>());
					secrets.retainAll(hidden);
					if (!secrets.isEmpty()) {
						continue;
					}
					if (variable.getValue() instanceof String) {
						function.environment.put(variable.getKey(), (String) variable.getValue());
					} else {
						String output = ENVIRONMENT_OUTPUT + id + outputs.size();
						outputs.put(output, Map.of("Value", variable.getValue()));
						function.environmentOutputs.put(output, variable.getKey());
					}
				}
				Object logGroup = ((Map<String, Object>) properties.getOrDefault("LoggingConfig", Map.of()))
						.get("LogGroup");
				if (logGroup != null) {
					function.logGroupOutput = LOG_GROUP_OUTPUT + id;
					outputs.put(function.logGroupOutput, Map.of("Value", logGroup));
				}
				functions.add(function);
				break;

			case "AWS::CloudFront::Distribution":
				Map<String, Object> config = (Map<String, Object>) properties.getOrDefault("DistributionConfig",
						Map.of());
				Set<String> functionOrigins = new LinkedHashSet<>();
				String filesOrigin = null;
				for (Object item : (List<Object>) config.getOrDefault("Origins", List.of())) {
					Map<String, Object> origin = (Map<String, Object>) item;
					if (origin.containsKey("S3OriginConfig")) {
						filesOrigin = (String) origin.get("Id");
					} else {
						functionOrigins.add((String) origin.get("Id"));
					}
				}
				Object defaultTarget = ((Map<String, Object>) config.getOrDefault("DefaultCacheBehavior", Map.of()))
						.get("TargetOriginId");
				isFrontEnd = (filesOrigin != null) && filesOrigin.equals(defaultTarget);
				for (Object item : (List<Object>) config.getOrDefault("CacheBehaviors", List.of())) {
					Map<String, Object> behaviour = (Map<String, Object>) item;
					if (functionOrigins.contains(behaviour.get("TargetOriginId"))) {
						String pattern = String.valueOf(behaviour.get("PathPattern"));
						functionPaths.add(pattern.endsWith("*") ? pattern.substring(0, pattern.length() - 1) : pattern);
					}
				}
				break;
			}
		}
		this.functions = List.copyOf(functions);
		this.isFrontEnd = isFrontEnd;
		this.functionPaths = List.copyOf(functionPaths);

		// Every resource left out, so nothing of the stack is deployed
		if (leftOut.size() == resources.size()) {
			this.templateBody = null;
			this.parameters = Set.of();
			return;
		}

		// What is kept must not need what is left out
		Map<String, Object> kept = new LinkedHashMap<>();
		for (Map.Entry<String, Object> resource : resources.entrySet()) {
			if (leftOut.contains(resource.getKey())) {
				continue;
			}
			Set<String> needs = references(resource.getValue(), new LinkedHashSet<>());
			needs.retainAll(leftOut);
			if (!needs.isEmpty()) {
				throw new IllegalStateException("In stack " + key + ", " + resource.getKey() + " needs "
						+ String.join(", ", needs) + ", which is left out when run locally");
			}
			kept.put(resource.getKey(), resource.getValue());
		}
		Map<String, Object> local = new LinkedHashMap<>(template);
		local.put("Resources", kept);

		// Outputs of what is left out go, and those the function needs are added
		Map<String, Object> keptOutputs = new LinkedHashMap<>();
		for (Map.Entry<String, Object> output : ((Map<String, Object>) template.getOrDefault("Outputs", Map.of()))
				.entrySet()) {
			Set<String> needs = references(output.getValue(), new LinkedHashSet<>());
			needs.retainAll(leftOut);
			if (needs.isEmpty()) {
				keptOutputs.put(output.getKey(), output.getValue());
			}
		}
		for (Map.Entry<String, Object> output : outputs.entrySet()) {
			Set<String> needs = references(output.getValue(), new LinkedHashSet<>());
			needs.retainAll(leftOut);
			if (!needs.isEmpty()) {
				throw new IllegalStateException("In stack " + key + ", the function's " + output.getKey()
						+ " needs " + String.join(", ", needs) + ", which is left out when run locally");
			}
			keptOutputs.put(output.getKey(), output.getValue());
		}
		local.put("Outputs", keptOutputs);

		// Only the parameters still used
		Set<String> used = references(kept, new LinkedHashSet<>());
		references(keptOutputs, used);
		Map<String, Object> parameters = new LinkedHashMap<>();
		for (Map.Entry<String, Object> parameter : ((Map<String, Object>) template.getOrDefault("Parameters",
				Map.of())).entrySet()) {
			if (used.contains(parameter.getKey())) {
				parameters.put(parameter.getKey(), parameter.getValue());
			}
		}
		if (parameters.isEmpty()) {
			local.remove("Parameters");
		} else {
			local.put("Parameters", parameters);
		}
		this.parameters = Set.copyOf(parameters.keySet());
		this.templateBody = mapper.writeValueAsString(local);
	}

	/**
	 * <p>
	 * Resource types AWS Emulator's CloudFormation does not have, left out on
	 * the emulator, as what stands in for each locally is reached by other
	 * means.
	 * <p>
	 * A DSQL cluster is stood in for by PostgreSQL, as the emulator's DSQL can
	 * not yet run what JPA sends, so only its identifier and ARN are read, such
	 * as by the function's settings and role.
	 */
	static final Set<String> NOT_ON_EMULATOR = Set.of("AWS::DSQL::Cluster");

	/**
	 * Takes out the resources of the types AWS Emulator lacks, putting a fixed
	 * local value where the template refers to each.
	 *
	 * @param template Template.
	 * @return Template without them.
	 */
	@SuppressWarnings("unchecked")
	static Map<String, Object> withoutUnsupported(Map<String, Object> template) {
		Map<String, Object> resources = (Map<String, Object>) template.getOrDefault("Resources", Map.of());
		Set<String> unsupported = new LinkedHashSet<>();
		for (Map.Entry<String, Object> resource : resources.entrySet()) {
			if (NOT_ON_EMULATOR.contains(String.valueOf(((Map<String, Object>) resource.getValue()).get("Type")))) {
				unsupported.add(resource.getKey());
			}
		}
		if (unsupported.isEmpty()) {
			return template;
		}
		Map<String, Object> local = new LinkedHashMap<>(template);
		Map<String, Object> kept = new LinkedHashMap<>(resources);
		kept.keySet().removeAll(unsupported);
		local.put("Resources", kept);
		return (Map<String, Object>) standIn(local, unsupported);
	}

	/**
	 * Puts a fixed local value in place of each reference to a resource left
	 * out.
	 */
	@SuppressWarnings("unchecked")
	private static Object standIn(Object value, Set<String> unsupported) {
		if (value instanceof Map) {
			Map<String, Object> map = (Map<String, Object>) value;
			if (map.size() == 1) {
				Object ref = map.get("Ref");
				if ((ref != null) && unsupported.contains(String.valueOf(ref))) {
					return "local-" + ref;
				}
				Object target = map.get("Fn::GetAtt");
				if (target != null) {
					List<Object> parts = (target instanceof List) ? (List<Object>) target
							: List.of((Object[]) String.valueOf(target).split("\\.", 2));
					String id = String.valueOf(parts.get(0));
					if (unsupported.contains(id)) {
						String attribute = (parts.size() > 1) ? String.valueOf(parts.get(1)) : "";
						return attribute.endsWith("Arn")
								? Map.of("Fn::Sub", "arn:aws:dsql:${AWS::Region}:${AWS::AccountId}:cluster/local-" + id)
								: "local-" + id;
					}
				}
			}
			Map<String, Object> copy = new LinkedHashMap<>();
			for (Map.Entry<String, Object> entry : map.entrySet()) {
				if ("DependsOn".equals(entry.getKey())) {
					Object dependsOn = entry.getValue();
					if (dependsOn instanceof List) {
						List<Object> remaining = new ArrayList<>((List<Object>) dependsOn);
						remaining.removeIf((item) -> unsupported.contains(String.valueOf(item)));
						if (!remaining.isEmpty()) {
							copy.put(entry.getKey(), remaining);
						}
					} else if (!unsupported.contains(String.valueOf(dependsOn))) {
						copy.put(entry.getKey(), dependsOn);
					}
				} else {
					copy.put(entry.getKey(), standIn(entry.getValue(), unsupported));
				}
			}
			return copy;
		} else if (value instanceof List) {
			List<Object> copy = new ArrayList<>();
			for (Object item : (List<Object>) value) {
				copy.add(standIn(item, unsupported));
			}
			return copy;
		}
		return value;
	}

	/**
	 * Finds the names a part of a template refers to: resources and parameters.
	 *
	 * @param value Part of the template.
	 * @param names Names found so far.
	 * @return The names.
	 */
	@SuppressWarnings("unchecked")
	static Set<String> references(Object value, Set<String> names) {
		if (value instanceof Map) {
			for (Map.Entry<String, Object> entry : ((Map<String, Object>) value).entrySet()) {
				switch (entry.getKey()) {
				case "Ref":
					names.add(String.valueOf(entry.getValue()));
					break;
				case "Fn::GetAtt":
					Object target = entry.getValue();
					names.add((target instanceof List) ? String.valueOf(((List<Object>) target).get(0))
							: String.valueOf(target).split("\\.")[0]);
					break;
				case "Fn::Sub":
					Object sub = entry.getValue();
					String text = (sub instanceof List) ? String.valueOf(((List<Object>) sub).get(0))
							: String.valueOf(sub);
					Matcher matcher = SUB_NAME.matcher(text);
					while (matcher.find()) {
						names.add(matcher.group(1));
					}
					if (sub instanceof List) {
						references(((List<Object>) sub).get(1), names);
					}
					break;
				case "DependsOn":
					Object dependsOn = entry.getValue();
					if (dependsOn instanceof List) {
						for (Object item : (List<Object>) dependsOn) {
							names.add(String.valueOf(item));
						}
					} else {
						names.add(String.valueOf(dependsOn));
					}
					break;
				default:
					references(entry.getValue(), names);
				}
			}
		} else if (value instanceof List) {
			for (Object item : (List<Object>) value) {
				references(item, names);
			}
		}
		return names;
	}

}
