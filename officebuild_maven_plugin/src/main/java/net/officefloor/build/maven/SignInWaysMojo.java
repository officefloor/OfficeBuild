package net.officefloor.build.maven;

import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.build.deployer.Deployer;

/**
 * <p>
 * Lists the ways the live application has of making an administrator, as the
 * parts signing people in declare them, knowing none itself. Each has its
 * <code>id</code> and <code>label</code>, and either the
 * <code>signInAddress</code> to sign in at in the web window, or the
 * <code>fields</code> to type on OfficeAssistant's page, each with its
 * <code>name</code>, <code>label</code> and whether it is <code>secret</code>.
 * <p>
 * Answers <code>ways</code>, with the <code>ways</code>, none when the
 * application has no way of signing in, or <code>not_deployed</code> or
 * <code>not_connected</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "sign-in-ways", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class SignInWaysMojo extends AbstractAwsComponentMojo {

	/**
	 * Status listing the ways.
	 */
	public static final String WAYS = "ways";

	/**
	 * Status when the application is not deployed.
	 */
	public static final String NOT_DEPLOYED = "not_deployed";

	@Override
	protected boolean isNameRequired() {
		return false;
	}

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		Deployer deployer = this.deployer();
		List<Deployer.AdministratorWay> ways;
		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			ways = deployer.administratorWays();
		} finally {
			thread.setContextClassLoader(previous);
		}
		if (ways == null) {
			answer.put("message", this.application + " is not live. Release it first");
			return NOT_DEPLOYED;
		}
		List<Map<String, Object>> listed = new ArrayList<>();
		for (Deployer.AdministratorWay way : ways) {
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("id", way.id());
			entry.put("label", way.label());
			if (way.signInAddress() != null) {
				entry.put("signInAddress", way.signInAddress());
			}
			List<Map<String, Object>> fields = new ArrayList<>();
			for (Deployer.AdministratorField field : way.fields()) {
				fields.add(Map.of("name", field.name(), "label", field.label(), "secret", field.isSecret()));
			}
			entry.put("fields", fields);
			listed.add(entry);
		}
		answer.put("ways", listed);
		return WAYS;
	}

}
