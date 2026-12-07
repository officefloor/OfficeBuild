package net.officefloor.build.quality;

/**
 * A problem found in an application's code.
 *
 * @param file    File, relative to the application's folder.
 * @param line    Line, or 0 when not known.
 * @param rule    Rule broken.
 * @param message What is wrong.
 *
 * @author Daniel Sagenschneider
 */
public record Problem(String file, int line, String rule, String message) {

	@Override
	public String toString() {
		return this.file + ":" + this.line + " " + this.rule + ": " + this.message;
	}

}
