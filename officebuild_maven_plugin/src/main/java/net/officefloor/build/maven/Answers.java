package net.officefloor.build.maven;

import java.io.Console;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.Function;

import org.apache.maven.plugin.logging.Log;

import net.officefloor.cloud.cloudformation.AfterDeploymentAsk;

/**
 * <p>
 * Answers what the work after deployment asks, such as the first
 * administrator's password.
 * <p>
 * An environment variable answers first, such as
 * <code>OFFICECLOUD_ADMINISTRATOR_PASSWORD</code>, for runs with no person.
 * Otherwise, when a person is at the terminal, it asks them, never showing a
 * secret answer and asking for it twice to catch a slip. Answers are never
 * logged.
 *
 * @author Daniel Sagenschneider
 */
public class Answers implements Function<AfterDeploymentAsk, Optional<String>> {

	/**
	 * Most tries at an answer before giving up.
	 */
	private static final int TRIES = 3;

	/**
	 * Asks the person at the terminal. Given in tests.
	 */
	interface Terminal {

		/**
		 * Asks for an answer shown as typed.
		 *
		 * @param prompt Prompt.
		 * @return Answer, or <code>null</code> if none.
		 */
		String readLine(String prompt);

		/**
		 * Asks for a secret answer, never shown.
		 *
		 * @param prompt Prompt.
		 * @return Answer, or <code>null</code> if none.
		 */
		char[] readPassword(String prompt);
	}

	private final Function<String, String> environmentVariables;

	private final Terminal terminal;

	private final Log log;

	/**
	 * Instantiate.
	 *
	 * @param environmentVariables Reads environment variables.
	 * @param isInteractive        Whether a person may be asked, such as not
	 *                             with Maven's batch mode.
	 * @param log                  {@link Log}.
	 */
	public Answers(Function<String, String> environmentVariables, boolean isInteractive, Log log) {
		this(environmentVariables, isInteractive ? terminal(System.console()) : null, log);
	}

	/**
	 * Instantiate.
	 *
	 * @param environmentVariables Reads environment variables.
	 * @param terminal             {@link Terminal}, or <code>null</code> if no
	 *                             person may be asked.
	 * @param log                  {@link Log}.
	 */
	Answers(Function<String, String> environmentVariables, Terminal terminal, Log log) {
		this.environmentVariables = environmentVariables;
		this.terminal = terminal;
		this.log = log;
	}

	private static Terminal terminal(Console console) {
		return (console == null) ? null : new Terminal() {

			@Override
			public String readLine(String prompt) {
				return console.readLine("%s", prompt);
			}

			@Override
			public char[] readPassword(String prompt) {
				return console.readPassword("%s", prompt);
			}
		};
	}

	@Override
	public Optional<String> apply(AfterDeploymentAsk ask) {

		// Without asking, such as in CI
		String variable = this.environmentVariables.apply(ask.getVariable());
		if ((variable != null) && !variable.isEmpty()) {
			return Optional.of(variable);
		}
		if (this.terminal == null) {
			this.log.info(ask.getQuestion() + ": not asked, as no one is at the terminal. Set " + ask.getVariable()
					+ " to give it");
			return Optional.empty();
		}

		// Ask, checking each answer so a slip is caught straight away
		String prompt = ask.getQuestion()
				+ ((ask.getDefaultAnswer() != null) ? " [" + ask.getDefaultAnswer() + "]" : "") + ": ";
		for (int attempt = 0; attempt < TRIES; attempt++) {
			String answer;
			if (ask.isSecret()) {
				char[] first = this.terminal.readPassword(prompt);
				if ((first == null) || (first.length == 0)) {
					return Optional.empty();
				}
				char[] again = this.terminal.readPassword("Again: ");
				boolean isSame = Arrays.equals(first, again);
				answer = new String(first);
				Arrays.fill(first, ' ');
				if (again != null) {
					Arrays.fill(again, ' ');
				}
				if (!isSame) {
					this.log.warn("They differ. Try again");
					continue;
				}
			} else {
				answer = this.terminal.readLine(prompt);
				if ((answer == null) || answer.isEmpty()) {
					return Optional.empty(); // the default, if any
				}
			}
			String problem = ask.check(answer);
			if (problem == null) {
				return Optional.of(answer);
			}
			this.log.warn(problem);
		}
		throw new IllegalArgumentException(ask.getQuestion() + ": no acceptable answer given");
	}

}
