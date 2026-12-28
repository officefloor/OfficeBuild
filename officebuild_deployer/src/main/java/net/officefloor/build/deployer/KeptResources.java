package net.officefloor.build.deployer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Carries forward each resource a component keeps, such as the user pool with
 * its people, when a later template of its stack no longer has it, as the
 * component was removed. So removing a component never deletes what it keeps,
 * and adding it again finds it as it was, under the same logical id, with
 * nothing imported. Only taking the application down deletes it, with its
 * stack.
 * <p>
 * A resource is kept when its <code>Metadata</code> has
 * {@link CloudFormationTemplate#KEPT_METADATA} true. It is carried forward as it
 * was last deployed, so it may refer only to what is still in the stack, such
 * as another resource kept.
 *
 * @author Daniel Sagenschneider
 */
final class KeptResources {

	private static final ObjectMapper mapper = new ObjectMapper();

	/**
	 * Pseudo parameters, which every template may refer to.
	 */
	private static final Set<String> PSEUDO = Set.of("AWS::AccountId", "AWS::NotificationARNs", "AWS::NoValue",
			"AWS::Partition", "AWS::Region", "AWS::StackId", "AWS::StackName", "AWS::URLSuffix");

	/**
	 * Indicates whether a resource is kept.
	 *
	 * @param resource Resource of a template.
	 * @return <code>true</code> if kept.
	 */
	@SuppressWarnings("unchecked")
	static boolean isKept(Object resource) {
		if (!(resource instanceof Map)) {
			return false;
		}
		Object metadata = ((Map<String, Object>) resource).get("Metadata");
		return (metadata instanceof Map) && Boolean.TRUE
				.equals(((Map<String, Object>) metadata).get(CloudFormationTemplate.KEPT_METADATA));
	}

	/**
	 * Carries forward what the deployed template keeps that the template no
	 * longer has.
	 *
	 * @param key          Key of the stack, for messages.
	 * @param templateBody Template about to be deployed.
	 * @param deployedBody Template last deployed, or <code>null</code> when the
	 *                     stack is new.
	 * @param names        Receives the logical id of each resource carried
	 *                     forward.
	 * @return The template to deploy, unchanged when nothing is carried forward.
	 * @throws IllegalStateException If what is carried forward refers to what is
	 *                               no longer in the stack.
	 */
	@SuppressWarnings("unchecked")
	static String carryForward(String key, String templateBody, String deployedBody, List<String> names)
			throws IllegalStateException {
		if ((deployedBody == null) || deployedBody.isBlank()) {
			return templateBody;
		}
		Map<String, Object> deployed = mapper.readValue(deployedBody, Map.class);
		Map<String, Object> deployedResources = (Map<String, Object>) deployed.getOrDefault("Resources", Map.of());
		Map<String, Object> template = mapper.readValue(templateBody, LinkedHashMap.class);
		Map<String, Object> resources = (Map<String, Object>) template.computeIfAbsent("Resources",
				(none) -> new LinkedHashMap<>());

		// Each resource kept, gone from the template
		Map<String, Object> carried = new LinkedHashMap<>();
		for (Map.Entry<String, Object> resource : deployedResources.entrySet()) {
			if (!resources.containsKey(resource.getKey()) && isKept(resource.getValue())) {
				carried.put(resource.getKey(), resource.getValue());
			}
		}
		if (carried.isEmpty()) {
			return templateBody;
		}

		// Each may refer only to what is still in the stack
		Set<String> present = new LinkedHashSet<>(resources.keySet());
		present.addAll(carried.keySet());
		present.addAll(((Map<String, Object>) template.getOrDefault("Parameters", Map.of())).keySet());
		present.addAll(PSEUDO);
		for (Map.Entry<String, Object> resource : carried.entrySet()) {
			Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) resource.getValue());

			// Created after what is gone needs nothing of it, as it already exists
			Object dependsOn = copy.get("DependsOn");
			if (dependsOn != null) {
				List<String> still = new ArrayList<>();
				for (Object item : (dependsOn instanceof List) ? (List<Object>) dependsOn : List.of(dependsOn)) {
					if (present.contains(String.valueOf(item))) {
						still.add(String.valueOf(item));
					}
				}
				if (still.isEmpty()) {
					copy.remove("DependsOn");
				} else {
					copy.put("DependsOn", still);
				}
			}
			Set<String> needs = LocalStack.references(copy, new LinkedHashSet<>());
			needs.removeAll(present);
			if (!needs.isEmpty()) {
				throw new IllegalStateException("In stack " + key + ", " + resource.getKey()
						+ " is kept, but needs " + String.join(", ", needs) + ", which is no longer there");
			}
			resources.put(resource.getKey(), copy);
			names.add(resource.getKey());
		}
		return mapper.writeValueAsString(template);
	}

	/**
	 * All access via static methods.
	 */
	private KeptResources() {
	}

}
