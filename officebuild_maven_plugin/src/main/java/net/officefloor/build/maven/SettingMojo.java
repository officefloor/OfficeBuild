package net.officefloor.build.maven;

import java.util.Map;
import java.util.Optional;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.cloud.cloudformation.ComponentInstaller;
import net.officefloor.cloud.cloudformation.ComponentNeed;

/**
 * Gives a need of a component that is a setting, such as the domain of sign in,
 * keeping it in the settings file of the component reading it. A secret or file
 * is never given here, as it goes straight to AWS.
 *
 * Answers <code>saved</code>, <code>not_valid</code>, or
 * <code>not_setting</code> when the need is not a setting of the component.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "setting", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class SettingMojo extends AbstractComponentMojo {

	/**
	 * Status once saved.
	 */
	public static final String SAVED = "saved";

	/**
	 * Status when the value is not valid for it.
	 */
	public static final String NOT_VALID = "not_valid";

	/**
	 * Status when the component has no such setting.
	 */
	public static final String NOT_SETTING = "not_setting";

	/**
	 * Id of the need.
	 */
	@Parameter(property = "officebuild.need", required = true)
	String need;

	/**
	 * Value of the setting.
	 */
	@Parameter(property = "officebuild.value", required = true)
	String value;

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		answer.put("need", this.need);
		ComponentInstaller installer = plugIns.getInstaller(component);
		Optional<ComponentNeed> found = (installer == null) ? Optional.empty()
				: installer.getNeeds().stream().filter((need) -> need.getId().equals(this.need)).findFirst();
		if (found.isEmpty() || found.get().getProperty().isEmpty()) {
			return NOT_SETTING;
		}
		String value = (this.value == null) ? "" : this.value.trim();
		if (!found.get().isValidSetting(value)) {
			found.get().getPattern().ifPresent((pattern) -> answer.put("pattern", pattern));
			return NOT_VALID;
		}
		plugIns.setProperty(found.get().getProperty().get(), value);
		answer.put("settings", plugIns.save());
		return SAVED;
	}

}
