package net.officefloor.build.quality;

import java.util.List;

/**
 * How severe a security finding is, as the AI and the tools both give it.
 *
 * @author Daniel Sagenschneider
 */
public class Severity {

	public static final String CRITICAL = "critical";

	public static final String HIGH = "high";

	public static final String MEDIUM = "medium";

	public static final String LOW = "low";

	/**
	 * Every severity, most severe first.
	 */
	public static final List<String> ALL = List.of(CRITICAL, HIGH, MEDIUM, LOW);

	/**
	 * Determines whether a severity is at or above another.
	 *
	 * @param severity  Severity.
	 * @param threshold Severity to be at or above.
	 * @return <code>true</code> when it is. An unknown severity is not.
	 */
	public static boolean isAtLeast(String severity, String threshold) {
		int index = ALL.indexOf(severity);
		int at = ALL.indexOf(threshold);
		return (index >= 0) && (at >= 0) && (index <= at);
	}

	private Severity() {
	}

}
