package net.officefloor.build.maven.plugin;

import java.util.List;

import net.officefloor.cloud.cloudformation.ComponentInstallContext;
import net.officefloor.cloud.cloudformation.ComponentInstaller;
import net.officefloor.cloud.cloudformation.ComponentNeed;

/**
 * Installer of a base, as <code>cognito</code> is, for testing.
 *
 * @author Daniel Sagenschneider
 */
public class BaseInstaller implements ComponentInstaller {

	@Override
	public List<ComponentNeed> getNeeds() {
		return List.of(ComponentNeed.setting("issuer", "Name shown in authenticator apps", "base.issuer", null));
	}

	@Override
	public void install(ComponentInstallContext context) {
		if (context.getProperty("base.callback").isEmpty()) {
			context.setProperty("base.callback", "/api/callback");
		}
	}

}
