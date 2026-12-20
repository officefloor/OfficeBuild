package net.officefloor.build.maven;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * Lists the needs of a component the application uses, and those of each
 * component it requires, with whether each is given: <code>given</code> or
 * <code>missing</code> for a setting, and <code>in_aws</code> for a secret or
 * file, which is checked once connected.
 *
 * Answers <code>needs</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "needs", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class NeedsMojo extends AbstractComponentMojo {

	/**
	 * Status listing the needs.
	 */
	public static final String NEEDS = "needs";

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		List<String> order = new ArrayList<>();
		InstallMojo.order(component, plugIns, order);
		answer.put("needs", needs(order, plugIns));
		return NEEDS;
	}

	/**
	 * Obtains the needs of the components, each marked by its component.
	 */
	static List<Map<String, Object>> needs(List<String> components, ComponentPlugIns plugIns) throws Exception {
		List<Map<String, Object>> needs = new ArrayList<>();
		for (String component : components) {
			for (Map<String, Object> need : plugIns.needs(component)) {
				Map<String, Object> marked = new LinkedHashMap<>();
				marked.put("component", component);
				marked.putAll(need);
				needs.add(marked);
			}
		}
		return needs;
	}

}
