package net.officefloor.build.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests checking the quality of a back end with PMD.
 *
 * @author Daniel Sagenschneider
 */
public class JavaQualityTest {

	@TempDir
	Path folder;

	@Test
	public void passesCleanCode() throws Exception {
		this.write("Greeting.java", """
				package app;

				public class Greeting {

					private final String name;

					public Greeting(String name) {
						this.name = name;
					}

					public String message() {
						return "Hello " + this.name;
					}
				}
				""");
		assertEquals(List.of(), this.check());
	}

	@Test
	public void findsEachProblemWithItsFileLineAndRule() throws Exception {
		this.write("Orders.java", """
				package app;

				public class Orders {

					private int unused;

					public void take(String order) {
						try {
							Integer.parseInt(order);
						} catch (NumberFormatException ex) {
						}
					}
				}
				""");
		assertEquals(List.of("app/src/main/java/app/Orders.java:5 UnusedPrivateField",
				"app/src/main/java/app/Orders.java:10 EmptyCatchBlock"), this.rules());
	}

	@Test
	public void aRuleTurnedOffIsAProblem() throws Exception {
		this.write("Quiet.java", """
				package app;

				@SuppressWarnings("PMD")
				public class Quiet {

					private int unused;

					public boolean same(String a, String b) {
						return a == b; // NOPMD
					}
				}
				""");
		List<Problem> problems = this.check();
		assertEquals(List.of("app/src/main/java/app/Quiet.java:6 Suppressed",
				"app/src/main/java/app/Quiet.java:9 Suppressed", "app/src/main/java/app/Quiet.java:9 Suppressed"),
				this.rules(problems));
		assertTrue(problems.get(0).message().contains("UnusedPrivateField"), problems.get(0).message());
	}

	@Test
	public void codeThatCanNotBeReadIsAProblem() throws Exception {
		this.write("Broken.java", "package app; public class Broken {");
		List<Problem> problems = this.check();
		assertEquals(List.of("app/src/main/java/app/Broken.java:0 NotRead"), this.rules(problems));
	}

	@Test
	public void noCodeHasNoProblem() throws Exception {
		assertEquals(List.of(), JavaQuality.check(this.folder, List.of(this.folder.resolve("app/src/main/java")),
				List.of(), null));
	}

	@Test
	public void theTemplatesCodePasses() throws Exception {
		Path template = Path.of(System.getProperty("user.home"), "OfficeTemplate", "app", "src", "main", "java");
		if (Files.isDirectory(template)) {
			assertEquals(List.of(), JavaQuality.check(template, List.of(template), List.of(), "17"));
		}
	}

	private void write(String file, String code) throws Exception {
		Path path = this.folder.resolve("app/src/main/java/app").resolve(file);
		Files.createDirectories(path.getParent());
		Files.writeString(path, code);
	}

	private List<Problem> check() throws Exception {
		return JavaQuality.check(this.folder, List.of(this.folder.resolve("app/src/main/java")), List.of(), "17");
	}

	private List<String> rules() throws Exception {
		return this.rules(this.check());
	}

	private List<String> rules(List<Problem> problems) {
		return problems.stream().map((problem) -> problem.file() + ":" + problem.line() + " " + problem.rule())
				.toList();
	}

}
