package net.officefloor.build.maven.plugin;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import net.officefloor.cloud.cloudformation.ComponentInstallContext;
import net.officefloor.cloud.cloudformation.ComponentInstaller;
import net.officefloor.cloud.cloudformation.ComponentNeed;

/**
 * Installer of a component needing a file the person gives, as Apple's key is,
 * for testing.
 *
 * @author Daniel Sagenschneider
 */
public class FileInstaller implements ComponentInstaller {

	@Override
	public List<ComponentNeed> getNeeds() {
		return List.of(ComponentNeed.file("key-file", "The key file", List.of("filed.key", "filed.key_id"),
				(file) -> {
					String content = new String(file, StandardCharsets.UTF_8);
					if (!content.startsWith("KEY ")) {
						throw new IllegalArgumentException("That is not the key file");
					}
					String[] parts = content.trim().split(" ");
					return Map.of("filed.key", parts[2], "filed.key_id", parts[1]);
				}));
	}

	@Override
	public void install(ComponentInstallContext context) {
	}

	@Override
	public void remove(ComponentInstallContext context) {
	}

}
