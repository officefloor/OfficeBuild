package net.officefloor.build.quality;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.analysis.ISourceFileCoverage;
import org.jacoco.core.tools.ExecFileLoader;

/**
 * Which lines of a back end's code its tests ran, from what JaCoCo's agent
 * measured.
 *
 * @author Daniel Sagenschneider
 */
public class BackEndCoverage {

	/**
	 * Works out which lines the tests ran.
	 *
	 * @param root     Application's folder, which the files are relative to.
	 * @param measured JaCoCo's file of what ran, or one not existing when nothing
	 *                 ran.
	 * @param classes  Folder of the module's built classes.
	 * @param sources  Folders of the module's code.
	 * @return For each file of code with a class, relative to the application's
	 *         folder, whether each line holding code was run.
	 * @throws IOException If fails to read.
	 */
	public static Map<String, Map<Integer, Boolean>> measure(Path root, Path measured, Path classes,
			List<Path> sources) throws IOException {
		Map<String, Map<Integer, Boolean>> lines = new TreeMap<>();
		if (!Files.isDirectory(classes)) {
			return lines;
		}
		ExecFileLoader loader = new ExecFileLoader();
		if (Files.isRegularFile(measured)) {
			loader.load(measured.toFile());
		}
		CoverageBuilder builder = new CoverageBuilder();
		new Analyzer(loader.getExecutionDataStore(), builder).analyzeAll(classes.toFile());
		for (ISourceFileCoverage file : builder.getSourceFiles()) {
			String relative = (file.getPackageName().isEmpty() ? "" : file.getPackageName() + "/") + file.getName();
			Path source = sources.stream().map((folder) -> folder.resolve(relative)).filter(Files::isRegularFile)
					.findFirst().orElse(null);
			if (source == null) {
				continue;
			}
			Map<Integer, Boolean> ran = new TreeMap<>();
			for (int line = file.getFirstLine(); (line > 0) && (line <= file.getLastLine()); line++) {
				int status = file.getLine(line).getStatus();
				if (status != ICounter.EMPTY) {
					ran.put(line, status != ICounter.NOT_COVERED);
				}
			}
			lines.put(root.toAbsolutePath().normalize().relativize(source.toAbsolutePath().normalize()).toString()
					.replace(File.separatorChar, '/'), ran);
		}
		return lines;
	}

}
