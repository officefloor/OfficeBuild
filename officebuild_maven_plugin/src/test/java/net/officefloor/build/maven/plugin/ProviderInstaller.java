package net.officefloor.build.maven.plugin;

import java.util.List;

import net.officefloor.cloud.cloudformation.ComponentInstallContext;
import net.officefloor.cloud.cloudformation.ComponentInstaller;
import net.officefloor.cloud.cloudformation.ComponentNeed;
import net.officefloor.cloud.cloudformation.ComponentValue;
import net.officefloor.cloud.cloudformation.ComponentValuesContext;

/**
 * Installer of a plug in of the base, as Google's is, for testing.
 *
 * @author Daniel Sagenschneider
 */
public class ProviderInstaller implements ComponentInstaller {

	@Override
	public List<ComponentNeed> getNeeds() {
		return List.of(ComponentNeed.setting("domain", "Start of the address", "base.domain", "[a-z-]+"),
				ComponentNeed.secret("client-secret", "Client secret", "base.provider.secret"));
	}

	@Override
	public void install(ComponentInstallContext context) {
		context.setProperty("provider.scopes", "email");
	}

	@Override
	public void remove(ComponentInstallContext context) {
		context.removeProperty("base.callback");
	}

	@Override
	public List<ComponentValue> getValues(ComponentValuesContext context) {
		String domain = context.getProperty("base.domain").orElse("none");
		return List.of(new ComponentValue("redirect", "Redirect address",
				"https://" + domain + ".auth." + context.getRegion() + ".example.com"),
				new ComponentValue("origin", "Origin", context.getApplicationAddress().orElse("not live")));
	}

}
