package net.officefloor.build.maven;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.cloud.cloudformation.ComponentInstaller;
import net.officefloor.cloud.cloudformation.ComponentNeed;

/**
 * <p>
 * Saves a need of a component that is a secret or a file straight to AWS, as
 * the person gives it while the release goes live, never through the AI and
 * never kept on this computer. A secret is given in the environment variable
 * {@link #SECRET_VARIABLE}. A file is given by its path, and read by the
 * component's own code into the secrets it names.
 * <p>
 * Answers <code>saved</code>, with the <code>secrets</code> saved, never their
 * values, <code>not_valid</code>, with why in plain words, never quoting what
 * was given, <code>not_secret</code> when the need is not a secret or file of
 * the component, <code>not_read</code> when the application as built reads
 * none of its secrets, so is built first, or <code>not_connected</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "provide-secret", requiresProject = true, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class ProvideSecretMojo extends AbstractAwsComponentMojo {

	/**
	 * Environment variable giving a secret's value.
	 */
	public static final String SECRET_VARIABLE = "OFFICEBUILD_SECRET";

	/**
	 * Status once saved.
	 */
	public static final String SAVED = "saved";

	/**
	 * Status when what is given is not valid for the need.
	 */
	public static final String NOT_VALID = "not_valid";

	/**
	 * Status when the need is not a secret or file of the component.
	 */
	public static final String NOT_SECRET = "not_secret";

	/**
	 * Status when the application as built reads none of the secrets.
	 */
	public static final String NOT_READ = "not_read";

	/**
	 * Id of the need.
	 */
	@Parameter(property = "officebuild.need", required = true)
	String need;

	/**
	 * File the person gave, for a need that is a file.
	 */
	@Parameter(property = "officebuild.file")
	File file;

	/**
	 * Obtains an environment variable. Given in tests.
	 */
	Function<String, String> environmentVariables = System::getenv;

	@Override
	protected String run(String component, ComponentPlugIns plugIns, Map<String, Object> answer) throws Exception {
		answer.put("need", this.need);
		ComponentInstaller installer = plugIns.getInstaller(component);
		Optional<ComponentNeed> found = (installer == null) ? Optional.empty()
				: installer.getNeeds().stream().filter((each) -> each.getId().equals(this.need)).findFirst();
		if (found.isEmpty() || (found.get().getKind() == ComponentNeed.Kind.SETTING)) {
			answer.put("message", this.need + " is not a secret or file of " + component);
			return NOT_SECRET;
		}

		// What the person gave, checked before AWS is asked
		Map<String, String> values;
		if (found.get().getKind() == ComponentNeed.Kind.SECRET) {
			String value = this.environmentVariables.apply(SECRET_VARIABLE);
			if ((value == null) || value.isBlank()) {
				answer.put("message", "Nothing was typed");
				return NOT_VALID;
			}
			values = Map.of(found.get().getSecrets().get(0), value.trim());
		} else {
			if ((this.file == null) || !this.file.isFile()) {
				answer.put("message", "No file was given");
				return NOT_VALID;
			}
			try {
				values = found.get().readFile(Files.readAllBytes(this.file.toPath()));
			} catch (IllegalArgumentException ex) {
				answer.put("message", ex.getMessage());
				return NOT_VALID;
			}
		}

		// Straight to AWS
		try {
			this.deployer().provideSecrets(values);
		} catch (IllegalArgumentException ex) {
			answer.put("message", ex.getMessage() + ". Build the application, then try again");
			return NOT_READ;
		}
		answer.put("secrets", new ArrayList<>(values.keySet()).stream().sorted().toList());
		return SAVED;
	}

}
