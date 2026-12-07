package net.officefloor.build.quality;

/**
 * A security finding of a tool that is not AI.
 *
 * @param source   Tool it is from: <code>secrets</code>, <code>back_end</code>
 *                 or <code>front_end</code>.
 * @param rule     Rule that found it.
 * @param file     File, relative to the application's folder.
 * @param line     Line, or 0 when not known.
 * @param severity {@link Severity}.
 * @param message  What was found, never holding a secret.
 *
 * @author Daniel Sagenschneider
 */
public record Finding(String source, String rule, String file, int line, String severity, String message) {

	@Override
	public String toString() {
		return this.severity + " " + this.file + ":" + this.line + " " + this.rule + ": " + this.message;
	}

}
