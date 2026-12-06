package net.officefloor.build.maven;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

/**
 * <p>
 * Lists the components the application can be made from, gathered from the
 * BOMs it imports, marking those it already uses. Given a name, gives that
 * component's guide, configuration and services instead.
 * <p>
 * Before an application exists, lists the components of the platform at this
 * plugin's version.
 * <p>
 * The answer is written as one line, <code>OFFICEBUILD_CATALOGUE</code>
 * followed by its JSON: <code>listed</code> with its <code>components</code>,
 * <code>described</code> with its <code>component</code>, or a failure,
 * <code>not_found</code> or <code>not_gathered</code>, with its
 * <code>message</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "catalogue", requiresProject = false, threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class CatalogueMojo extends AbstractCatalogueMojo {

	/**
	 * Status of the list.
	 */
	public static final String LISTED = "listed";

	/**
	 * Status of one component described.
	 */
	public static final String DESCRIBED = "described";

	/**
	 * Name of the component to describe. All are listed when not given.
	 */
	@Parameter(property = "officebuild.name")
	String name;

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Catalogue catalogue = this.gather();
		List<Catalogue.Used> used = this.used();
		Map<String, Object> answer = new LinkedHashMap<>();
		if ((this.name == null) || this.name.isBlank()) {
			List<Map<String, Object>> components = catalogue.list(used);
			answer.put("components", components);
			this.answer(LISTED, answer);
			getLog().info("Listed " + components.size() + " components");
		} else {
			Map<String, Object> component = catalogue.describe(this.name.trim(), used);
			if (component == null) {
				throw this.fail(NOT_FOUND,
						"No component is named " + this.name + ". The components are " + catalogue.getNames());
			}
			answer.put("component", component);
			this.answer(DESCRIBED, answer);
		}
	}

}
