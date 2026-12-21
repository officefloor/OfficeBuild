package net.officefloor.build.maven;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;

import net.officefloor.build.run.RunDescription;
import net.officefloor.cloud.awsemulator.AwsEmulator;
import net.officefloor.build.run.LocalRun;
import net.officefloor.build.run.UsageFiles;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * Runs the application locally, as on AWS, until stopped, through
 * {@link LocalRun}: ensures AWS Emulator is running, removes what the
 * application deployed to it before, deploys what the function uses, loads the
 * seed data from <code>seed</code>, puts back the usage kept in
 * <code>changes</code>, then runs the function behind a local function URL
 * serving the front end. Stopping it leaves the emulator running.
 * <p>
 * Run it in the project of the application's back end, once built. Each
 * status is written as one line, <code>OFFICEBUILD_RUN</code> followed by its
 * JSON, so a tool can follow it: <code>running</code> with the
 * <code>address</code>, or a failure such as <code>seed_not_loaded</code> with
 * its <code>message</code>.
 *
 * @author Daniel Sagenschneider
 */
@Mojo(name = "run", threadSafe = true, requiresDependencyResolution = ResolutionScope.RUNTIME)
public class RunMojo extends AbstractMojo {

	/**
	 * Start of each status line.
	 */
	public static final String STATUS_LINE = "OFFICEBUILD_RUN ";

	/**
	 * Status once the running application stops by itself.
	 */
	public static final String APPLICATION_STOPPED = "application_stopped";

	/**
	 * Environment of the assembly run locally.
	 */
	public static final String LOCAL_ENVIRONMENT = "local";

	/**
	 * The components: folders, relative to the project, or built jars.
	 */
	@Parameter(property = "officebuild.components", required = true)
	List<File> components;

	/**
	 * Name of the application, naming its stacks.
	 */
	@Parameter(property = "officebuild.application", required = true)
	String application;

	/**
	 * Folder of the application: holding <code>seed</code> and
	 * <code>changes</code>. Where Maven is run, by default.
	 */
	@Parameter(property = "officebuild.applicationFolder")
	File applicationFolder;

	/**
	 * Port the application is on.
	 */
	@Parameter(property = "officebuild.port", defaultValue = "8443")
	int port;

	/**
	 * How AWS Emulator runs: <code>auto</code>, the installed emulator if found
	 * otherwise Docker, <code>installed</code> or <code>docker</code>.
	 */
	@Parameter(property = "officebuild.emulator", defaultValue = "auto")
	String emulator;

	/**
	 * Port of AWS Emulator.
	 */
	@Parameter(property = "officebuild.emulatorPort", defaultValue = "" + LocalRun.RUN_EMULATOR_PORT)
	int emulatorPort;

	/**
	 * Port a debugger attaches to the function on, on loopback only. None when
	 * not given.
	 */
	@Parameter(property = "officebuild.debug", defaultValue = "0")
	int debugPort;

	/**
	 * Change being worked on, whose usage is put back, such as
	 * <code>2026-12-04T10-15-00Z</code>.
	 */
	@Parameter(property = "officebuild.change")
	String change;

	/**
	 * Prompt whose change is tried, as <code>&lt;change&gt;/&lt;prompt&gt;</code>,
	 * keeping the usage lines. None are kept when not given.
	 */
	@Parameter(property = "officebuild.prompt")
	String prompt;

	/**
	 * Prompt the change started from, as
	 * <code>&lt;change&gt;/&lt;prompt&gt;</code>, whose usage is also put back.
	 */
	@Parameter(property = "officebuild.startedFrom")
	String startedFrom;

	/**
	 * File each request the application answers is added to, one JSON line
	 * each, so an attack on it is proven made. None are recorded when not given.
	 */
	@Parameter(property = "officebuild.requests")
	File requests;

	/**
	 * Serves the application as deployed to AWS Emulator, at this address, in
	 * place of deploying it, as a stand in for its hosting, which AWS Emulator
	 * lacks. Nothing deployed is changed. Never for AWS.
	 */
	@Parameter(property = "officebuild.served")
	String served;

	/**
	 * Directory of the project.
	 */
	@Parameter(defaultValue = "${project.basedir}", readonly = true)
	File baseDirectory;

	/**
	 * Class path of this project when running: its classes and libraries.
	 */
	@Parameter(defaultValue = "${project.runtimeClasspathElements}", readonly = true)
	List<String> classpathElements;

	private static final ObjectMapper mapper = new ObjectMapper();

	@Override
	public void execute() throws MojoExecutionException, MojoFailureException {
		Path base = this.baseDirectory.toPath().toAbsolutePath().normalize();

		// What to run, as the build describes it for the tests and an IDE
		RunDescription description = description(this.components, this.application, this.classpathElements,
				this.baseDirectory, this.applicationFolder);
		Path folder = description.getApplicationFolder();
		AwsEmulator.Mode mode;
		UsageFiles usage;
		try {
			mode = AwsEmulator.Mode.of(this.emulator);
			usage = new UsageFiles(folder.resolve("changes"), this.change,
					(this.prompt == null) ? null : UsageFiles.Prompt.parse(this.prompt),
					(this.startedFrom == null) ? null : UsageFiles.Prompt.parse(this.startedFrom),
					java.time.Clock.systemUTC());
		} catch (IllegalArgumentException ex) {
			throw new MojoFailureException(ex.getMessage(), ex);
		}
		Path work = base.resolve("target").resolve("officebuild").resolve("run");
		LocalRun.Configuration configuration;
		try {
			configuration = description.configure(work, getLog()::info);
		} catch (Exception ex) {
			throw new MojoFailureException(ex.getMessage(), ex);
		}
		if (this.requests != null) {
			configuration.requests(this.requests.toPath().toAbsolutePath());
		}
		if ((this.served != null) && !this.served.isBlank()) {
			configuration.served(this.served);
		} else {
			configuration.usage(usage);
		}
		configuration.emulator(mode, this.emulatorPort).port(this.port).debug(this.debugPort)
				.lines((line) -> getLog().info("[" + this.application + "] " + line));

		// Run, finding the seed types and work in the modules the application uses
		LocalRun run;
		Thread thread = Thread.currentThread();
		ClassLoader previous = thread.getContextClassLoader();
		try (URLClassLoader modules = DeployMojo.applicationClassLoader(this.classpathElements)) {
			thread.setContextClassLoader(modules);
			try {
				run = LocalRun.start(configuration);
			} catch (LocalRun.RunFailure ex) {
				this.status(ex.getStatus().getName(), Map.of("message", String.valueOf(ex.getMessage())));
				throw new MojoFailureException(ex.getMessage(), ex);
			}
			Runtime.getRuntime().addShutdownHook(new Thread(run::close));
			this.status(LocalRun.Status.RUNNING.getName(), Map.of("address", run.getAddress(), "certificate",
					work.resolve(LocalRun.CERTIFICATE_FILE).toString()));

			// Until stopped
			while (run.isAlive()) {
				Thread.sleep(500);
			}
			this.status(APPLICATION_STOPPED, Map.of("message", this.application + " stopped by itself"));
			run.close();
			throw new MojoFailureException(this.application + " stopped by itself");
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		} catch (java.io.IOException ex) {
			throw new MojoExecutionException(ex.getMessage(), ex);
		} finally {
			thread.setContextClassLoader(previous);
		}
	}

	/**
	 * Describes what to run.
	 *
	 * @param components        Components, relative to the project or absolute.
	 * @param application       Name of the application.
	 * @param classPath         Runtime class path of the project.
	 * @param project           Directory of the project.
	 * @param applicationFolder Folder of the application, or <code>null</code>
	 *                          to find it.
	 * @return {@link RunDescription}.
	 */
	static RunDescription description(List<File> components, String application, List<String> classPath,
			File project, File applicationFolder) {
		Path base = project.toPath().toAbsolutePath().normalize();
		List<Path> locations = components.stream()
				.map((component) -> (component.isAbsolute() ? component.toPath() : base.resolve(component.toPath()))
						.normalize())
				.toList();
		Path folder = (applicationFolder != null) ? applicationFolder.toPath().toAbsolutePath().normalize()
				: RunDescription.findApplicationFolder(base);
		return new RunDescription(application, locations, classPath, folder, base);
	}

	/**
	 * Writes a status line.
	 */
	private void status(String status, Map<String, String> details) {
		Map<String, String> line = new LinkedHashMap<>();
		line.put("status", status);
		line.putAll(details);
		getLog().info(STATUS_LINE + mapper.writeValueAsString(line));
	}

}
