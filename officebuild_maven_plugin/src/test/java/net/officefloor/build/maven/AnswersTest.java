package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;

import net.officefloor.cloud.cloudformation.AfterDeploymentAsk;

/**
 * Tests {@link Answers} to what the work after deployment asks.
 *
 * @author Daniel Sagenschneider
 */
public class AnswersTest {

	private static final AfterDeploymentAsk USERNAME = new AfterDeploymentAsk("administrator.username",
			"User name of the first administrator", false, "admin", null);

	private static final AfterDeploymentAsk PASSWORD = new AfterDeploymentAsk("administrator.password",
			"Password of the first administrator", true, null,
			(answer) -> (answer.length() < 12) ? "Use at least 12 characters" : null);

	/**
	 * Terminal answering in turn, recording each prompt and what was logged.
	 */
	private static class Typed extends SystemStreamLog implements Answers.Terminal {

		private final Deque<String> typed;

		private final List<String> prompts = new ArrayList<>();

		private final List<String> logged = new ArrayList<>();

		private Typed(String... typed) {
			this.typed = new ArrayDeque<>(List.of(typed));
		}

		@Override
		public String readLine(String prompt) {
			this.prompts.add(prompt);
			return this.typed.poll();
		}

		@Override
		public char[] readPassword(String prompt) {
			this.prompts.add(prompt);
			String next = this.typed.poll();
			return (next == null) ? null : next.toCharArray();
		}

		@Override
		public void info(CharSequence content) {
			this.logged.add(content.toString());
		}

		@Override
		public void warn(CharSequence content) {
			this.logged.add(content.toString());
		}
	}

	@Test
	public void environmentVariableAnswersWithoutAsking() {
		Typed terminal = new Typed();
		Answers answers = new Answers(Map.of("OFFICECLOUD_ADMINISTRATOR_PASSWORD", "from-the-variable")::get, terminal,
				terminal);
		assertEquals(Optional.of("from-the-variable"), answers.apply(PASSWORD));
		assertEquals(List.of(), terminal.prompts, "Not asked");
	}

	@Test
	public void noOneToAsk() {
		Typed log = new Typed();
		Answers answers = new Answers((name) -> null, null, log);
		assertEquals(Optional.empty(), answers.apply(PASSWORD));
		assertTrue(log.logged.get(0).contains("OFFICECLOUD_ADMINISTRATOR_PASSWORD"), "Says how to give it");
	}

	@Test
	public void asksShowingTheDefault() {
		Typed terminal = new Typed("");
		Answers answers = new Answers((name) -> null, terminal, terminal);
		assertEquals(Optional.empty(), answers.apply(USERNAME), "Empty, so the default is used");
		assertEquals(List.of("User name of the first administrator [admin]: "), terminal.prompts);
	}

	@Test
	public void secretAskedTwiceAndCheckedNeverLogged() {
		String good = "a-good-long-password";
		Typed terminal = new Typed("short", "short", good, "a-slip-in-typing", good, good);
		Answers answers = new Answers((name) -> null, terminal, terminal);
		assertEquals(Optional.of(good), answers.apply(PASSWORD));
		assertEquals(List.of("Use at least 12 characters", "They differ. Try again"), terminal.logged);
		assertFalse(String.join("", terminal.logged).contains(good), "Never logged");
	}

	@Test
	public void givesUpAfterTries() {
		Typed terminal = new Typed("short", "short", "short", "short", "short", "short");
		Answers answers = new Answers((name) -> null, terminal, terminal);
		IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> answers.apply(PASSWORD));
		assertFalse(failure.getMessage().contains("short"), "Never shows the answer");
	}

}
