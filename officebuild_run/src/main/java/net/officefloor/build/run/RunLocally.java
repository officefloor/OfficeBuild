package net.officefloor.build.run;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import net.officefloor.cloud.awsemulator.AwsEmulator;

/**
 * <p>
 * Runs the application locally from an IDE, as <code>officebuild:run</code>
 * runs it, until Enter or Ctrl+C. It runs what the build last described, so the
 * project is built first, and the function runs the classes the IDE compiles.
 * <p>
 * Its one argument is the folder of the project or application, the working
 * folder when not given. System properties:
 * <ul>
 * <li><code>officebuild.port</code>, the application's port, 8443 by
 * default;</li>
 * <li><code>officebuild.emulatorPort</code>, the emulator's port, kept
 * running;</li>
 * <li><code>officebuild.debug</code>, a port a debugger attaches to the
 * function on;</li>
 * <li><code>officecloud.emulator.mode</code>, <code>installed</code> or
 * <code>docker</code>.</li>
 * </ul>
 *
 * @author Daniel Sagenschneider
 */
public class RunLocally {

	/**
	 * Runs the application until stopped.
	 *
	 * @param args Folder of the project or application, optionally.
	 * @throws Exception If fails to run.
	 */
	public static void main(String... args) throws Exception {
		Path folder = Path.of((args.length > 0) ? args[0] : "");
		RunDescription description = RunDescription.find(folder);
		LocalRun.Configuration configuration = description
				.configure(description.getProject().resolve("target").resolve("officebuild").resolve("run"),
						System.out::println)
				.emulator(AwsEmulator.getConfiguredMode(),
						Integer.getInteger("officebuild.emulatorPort", LocalRun.RUN_EMULATOR_PORT))
				.port(Integer.getInteger("officebuild.port", LocalRun.DEFAULT_PORT))
				.debug(Integer.getInteger("officebuild.debug", 0)).lines(System.out::println);
		LocalRun run;
		try {
			run = LocalRun.start(configuration);
		} catch (LocalRun.RunFailure ex) {
			System.err.println(ex.getStatus().getName() + ": " + ex.getMessage());
			System.exit(1);
			return;
		}

		// Stop once, on Enter or Ctrl+C
		AtomicBoolean isStopped = new AtomicBoolean(false);
		Runnable stop = () -> {
			if (isStopped.compareAndSet(false, true)) {
				run.close();
			}
		};
		Runtime.getRuntime().addShutdownHook(new Thread(stop));
		System.out.println();
		System.out.println(description.getApplication() + " is running at " + run.getAddress());
		System.out.println("Press Enter to stop.");
		Thread input = new Thread(() -> {
			try {
				new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
			} catch (Exception ex) {
				// Stopping
			}
			stop.run();
		}, "officebuild-stop");
		input.setDaemon(true);
		input.start();
		while (run.isAlive() && !isStopped.get()) {
			Thread.sleep(500);
		}
		if (!isStopped.get()) {
			System.err.println(description.getApplication() + " stopped by itself");
			stop.run();
			System.exit(1);
		}
	}

}
