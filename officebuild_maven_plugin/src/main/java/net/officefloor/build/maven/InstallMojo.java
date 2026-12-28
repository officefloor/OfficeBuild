package net.officefloor.build.maven;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * Installs a component the application's <code>pom.xml</code> now uses, running
 * the installer of each component it requires first, then its own. Each
 * installer may run again, keeping what is already set.
 *
 * Answers <code>installed</code>, with the components installed in order, the
 * settings files changed, and each need with whether it is given.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "install", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class InstallMojo extends AbstractComponentMojo {

	/**
	 * Status once installed.
	 */
	public static final String INSTALLED = "installed";

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		List<String> order = new ArrayList<>();
		order(component, plugIns, order);
		for (String installing : order) {
			plugIns.install(installing);
		}
		answer.put("installed", order);
		answer.put("settings", plugIns.save());
		answer.put("needs", NeedsMojo.needs(order, plugIns));
		return INSTALLED;
	}

	/**
	 * Orders the components, each it requires first.
	 */
	static void order(String component, ComponentPlugIns plugIns, List<String> order) {
		if (order.contains(component)) {
			return;
		}
		ComponentPlugIns.Used used = plugIns.getUsed(component);
		if (used == null) {
			throw new IllegalStateException(
					component + " is required, but is not in the application. Is its version wrong?");
		}
		for (String required : used.requires()) {
			order(required, plugIns, order);
		}
		order.add(component);
	}

}
