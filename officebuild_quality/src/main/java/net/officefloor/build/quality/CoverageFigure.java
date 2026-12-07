package net.officefloor.build.quality;

import java.util.Map;
import java.util.Set;

/**
 * How many of the changed lines holding code the tests ran.
 *
 * @param lines   Changed lines holding code.
 * @param covered Of those, the lines the tests ran.
 *
 * @author Daniel Sagenschneider
 */
public record CoverageFigure(int lines, int covered) {

	/**
	 * Works out the figure.
	 *
	 * @param ran     For each file, whether each line holding code was run.
	 * @param changed For each file, its changed lines.
	 * @return {@link CoverageFigure}.
	 */
	public static CoverageFigure of(Map<String, Map<Integer, Boolean>> ran, Map<String, Set<Integer>> changed) {
		int lines = 0;
		int covered = 0;
		for (Map.Entry<String, Map<Integer, Boolean>> file : ran.entrySet()) {
			Set<Integer> changedLines = changed.get(file.getKey());
			if (changedLines == null) {
				continue;
			}
			for (Map.Entry<Integer, Boolean> line : file.getValue().entrySet()) {
				if (changedLines.contains(line.getKey())) {
					lines++;
					if (line.getValue()) {
						covered++;
					}
				}
			}
		}
		return new CoverageFigure(lines, covered);
	}

}
