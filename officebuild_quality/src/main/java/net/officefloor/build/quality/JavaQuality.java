package net.officefloor.build.quality;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

import net.sourceforge.pmd.PMDConfiguration;
import net.sourceforge.pmd.PmdAnalysis;
import net.sourceforge.pmd.lang.LanguageVersion;
import net.sourceforge.pmd.lang.java.JavaLanguageModule;
import net.sourceforge.pmd.lang.rule.RuleSet;
import net.sourceforge.pmd.reporting.Report;
import net.sourceforge.pmd.reporting.RuleViolation;

/**
 * <p>
 * Checks the quality of an application's back end with PMD.
 * <p>
 * The rules are held here, never in the application, so the code checked can
 * not change them. A rule turned off in the code, with
 * <code>@SuppressWarnings</code> or a comment, is itself a problem.
 *
 * @author Daniel Sagenschneider
 */
public class JavaQuality {

	/**
	 * Rules, a PMD rule set on the class path.
	 */
	public static final String RULES = "net/officefloor/build/quality/pmd.xml";

	/**
	 * Rule of a rule turned off in the code.
	 */
	public static final String SUPPRESSED = "Suppressed";

	/**
	 * Rule of code that could not be read.
	 */
	public static final String NOT_READ = "NotRead";

	/**
	 * Java version, when none is given.
	 */
	public static final String DEFAULT_JAVA_VERSION = "17";

	/**
	 * Checks the code.
	 *
	 * @param root        Application's folder, which the problems' files are
	 *                    relative to.
	 * @param sources     Folders of the code to check. Those not existing are
	 *                    left out.
	 * @param classpath   Class path of the code, so types are known.
	 * @param javaVersion Java version of the code, such as <code>17</code>, or
	 *                    <code>null</code> for the default.
	 * @return Problems, by file then line. Empty when there are none.
	 * @throws IOException If fails to read the rules.
	 */
	public static List<Problem> check(Path root, List<Path> sources, List<Path> classpath, String javaVersion)
			throws IOException {
		List<Path> existing = sources.stream().filter(Files::isDirectory).toList();
		if (existing.isEmpty()) {
			return List.of();
		}

		PMDConfiguration configuration = new PMDConfiguration();
		JavaLanguageModule java = JavaLanguageModule.getInstance();
		String version = ((javaVersion == null) || javaVersion.isBlank()) ? DEFAULT_JAVA_VERSION : javaVersion.strip();
		LanguageVersion languageVersion = java.getVersion(version);
		configuration.setDefaultLanguageVersion(languageVersion != null ? languageVersion : java.getLatestVersion());
		configuration.setIgnoreIncrementalAnalysis(true);
		configuration.setThreads(0);
		existing.forEach(configuration::addInputPath);
		String auxiliary = classpath.stream().filter(Files::exists).map(Path::toString)
				.collect(Collectors.joining(File.pathSeparator));
		if (!auxiliary.isEmpty()) {
			configuration.prependAuxClasspath(auxiliary);
		}

		List<Problem> problems = new ArrayList<>();
		try (PmdAnalysis pmd = PmdAnalysis.create(configuration)) {
			RuleSet rules = pmd.newRuleSetLoader().loadFromString("pmd.xml", rules());
			pmd.addRuleSet(rules);
			Report report = pmd.performAnalysisAndCollectReport();
			if (!report.getConfigurationErrors().isEmpty()) {
				Report.ConfigurationError error = report.getConfigurationErrors().get(0);
				throw new IllegalStateException(
						"The rule " + error.rule().getName() + " is not set up: " + error.issue());
			}
			for (RuleViolation violation : report.getViolations()) {
				problems.add(problem(root, violation, violation.getRule().getName(), violation.getDescription()));
			}
			for (Report.SuppressedViolation suppressed : report.getSuppressedViolations()) {
				RuleViolation violation = suppressed.getRuleViolation();
				problems.add(problem(root, violation, SUPPRESSED, "The rule " + violation.getRule().getName()
						+ " is turned off here, which is not allowed. Fix what it finds: " + violation.getDescription()));
			}
			for (Report.ProcessingError error : report.getProcessingErrors()) {
				problems.add(new Problem(relative(root, Path.of(error.getFileId().getAbsolutePath())), 0, NOT_READ,
						"The code could not be read: " + error.getMsg()));
			}
		}
		problems.sort(Comparator.comparing(Problem::file).thenComparingInt(Problem::line)
				.thenComparing(Problem::rule));
		return problems;
	}

	/**
	 * Reads the rules.
	 */
	private static String rules() throws IOException {
		try (InputStream input = JavaQuality.class.getClassLoader().getResourceAsStream(RULES)) {
			if (input == null) {
				throw new IOException("No rules at " + RULES);
			}
			return new String(input.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static Problem problem(Path root, RuleViolation violation, String rule, String message) {
		return new Problem(relative(root, Path.of(violation.getFileId().getAbsolutePath())), violation.getBeginLine(),
				rule, message);
	}

	private static String relative(Path root, Path file) {
		Path absolute = file.toAbsolutePath().normalize();
		Path from = root.toAbsolutePath().normalize();
		return (absolute.startsWith(from) ? from.relativize(absolute) : absolute).toString().replace(File.separatorChar,
				'/');
	}

}
