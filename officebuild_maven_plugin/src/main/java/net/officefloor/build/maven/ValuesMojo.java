package net.officefloor.build.maven;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.cloud.cloudformation.ComponentValue;

/**
 * Gives the values a component works out for elsewhere, such as the address a
 * provider's console needs, so the AI never guesses one.
 *
 * Answers <code>values</code>, or <code>no_region</code> before the
 * application's Region is set.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "values", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class ValuesMojo extends AbstractComponentMojo {

	/**
	 * Status giving the values.
	 */
	public static final String VALUES = "values";

	/**
	 * Status when the Region is not yet set.
	 */
	public static final String NO_REGION = "no_region";

	/**
	 * Region of the application.
	 */
	@Parameter(property = "officebuild.region")
	String region;

	/**
	 * Address of the application, once live. The domain chosen for it is used
	 * in its place, as that is where it is found, known before it is first live.
	 */
	@Parameter(property = "officebuild.address")
	String address;

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		if ((this.region == null) || this.region.isBlank()) {
			answer.put("message", "Set the application's Region first, as the values are of it");
			return NO_REGION;
		}
		List<Map<String, Object>> values = new ArrayList<>();
		String address = DomainMojo.address(this.resourcesDirectory.toPath())
				.orElse(((this.address == null) || this.address.isBlank()) ? null : this.address.trim());
		for (ComponentValue value : plugIns.values(component, this.region.trim(), address)) {
			Map<String, Object> data = new LinkedHashMap<>();
			data.put("id", value.getId());
			data.put("description", value.getDescription());
			data.put("value", value.getValue());
			values.add(data);
		}
		answer.put("values", values);
		return VALUES;
	}

}
