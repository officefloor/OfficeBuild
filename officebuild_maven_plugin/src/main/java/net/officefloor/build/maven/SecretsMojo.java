package net.officefloor.build.maven;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.build.deployer.Deployer;
import net.officefloor.cloud.cloudformation.ComponentInstaller;
import net.officefloor.cloud.cloudformation.ComponentNeed;

/**
 * <p>
 * Lists each secret the application reads that is given, such as Google's
 * client secret, and whether it is in AWS, never reading a value. So the
 * release asks the person only for what is missing, and a release from another
 * computer of the team, finding all there, asks nothing.
 * <p>
 * Each need of a component that is a secret or a file is listed with its
 * component, <code>in_aws</code> once each of its secrets is, else
 * <code>missing</code>. Any other secret the application reads that is given is
 * listed in <code>others</code>.
 * <p>
 * Answers <code>secrets</code>, with <code>missing</code> the count missing, or
 * <code>not_connected</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "secrets", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class SecretsMojo extends AbstractAwsComponentMojo {

	/**
	 * Status listing the secrets.
	 */
	public static final String SECRETS = "secrets";

	/**
	 * State of a secret in AWS.
	 */
	public static final String IN_AWS = "in_aws";

	/**
	 * State of a secret not yet in AWS.
	 */
	public static final String MISSING = "missing";

	@Override
	protected boolean isNameRequired() {
		return false;
	}

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		Deployer deployer = this.deployer();
		Map<String, Deployer.ProvidedSecret> provided = new HashMap<>();
		for (Deployer.ProvidedSecret secret : deployer.providedSecrets()) {
			provided.put(secret.name(), secret);
		}

		// Each need that is a secret or a file, of the components named
		List<String> components = component.isEmpty() ? plugIns.getNames() : List.of(component);
		List<Map<String, Object>> needs = new ArrayList<>();
		Set<String> covered = new HashSet<>();
		int missing = 0;
		for (String name : components) {
			ComponentInstaller installer = plugIns.getInstaller(name);
			if (installer == null) {
				continue;
			}
			for (ComponentNeed need : installer.getNeeds()) {
				if (need.getKind() == ComponentNeed.Kind.SETTING) {
					continue;
				}
				boolean isInAws = true;
				for (String secret : need.getSecrets()) {
					covered.add(secret);
					Deployer.ProvidedSecret found = provided.get(secret);
					isInAws &= (found != null) && found.isInAws();
				}
				Map<String, Object> listed = new LinkedHashMap<>();
				listed.put("component", name);
				listed.putAll(need.toDescription());
				listed.put("state", isInAws ? IN_AWS : MISSING);
				needs.add(listed);
				missing += isInAws ? 0 : 1;
			}
		}

		// Any other the application reads, such as of a component with no plug in
		List<Map<String, Object>> others = new ArrayList<>();
		if (component.isEmpty()) {
			for (Deployer.ProvidedSecret secret : provided.values()) {
				if (covered.contains(secret.name())) {
					continue;
				}
				Map<String, Object> listed = new LinkedHashMap<>();
				listed.put("secret", secret.name());
				listed.put("description", secret.description());
				listed.put("state", secret.isInAws() ? IN_AWS : MISSING);
				others.add(listed);
				missing += secret.isInAws() ? 0 : 1;
			}
			others.sort((a, b) -> String.valueOf(a.get("secret")).compareTo(String.valueOf(b.get("secret"))));
		}
		answer.put("needs", needs);
		answer.put("others", others);
		answer.put("missing", missing);
		return SECRETS;
	}

}
