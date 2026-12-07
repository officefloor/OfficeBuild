package net.officefloor.build.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the <code>security</code> goal. What each tool finds is tested in
 * <code>officebuild_quality</code>.
 *
 * @author Daniel Sagenschneider
 */
public class SecurityMojoTest {

	@TempDir
	Path folder;

	private final List<String> infos = new ArrayList<>();

	@Test
	public void answersTheFindings() throws Exception {
		Files.createDirectories(this.folder.resolve("app"));
		Files.writeString(this.folder.resolve("app/Keys.java"), "class Keys {\n\tString key = \"AKIA"
				+ "ABCDEFGHIJKLMNOP\";\n}\n");
		this.git("init", "--quiet");
		this.mojo(this.folder.toFile()).execute();
		assertEquals("OFFICEBUILD_SECURITY {\"status\":\"scanned\",\"findings\":[{\"source\":\"secrets\","
				+ "\"rule\":\"aws_access_key\",\"file\":\"app/Keys.java\",\"line\":2,\"severity\":\"critical\","
				+ "\"message\":\"An AWS access key is in the code\"}]}", this.answer());
		assertTrue(this.infos.stream().noneMatch((info) -> info.contains("ABCDEFGHIJKLMNOP")), "Secret never shown");
	}

	@Test
	public void saysWhenItCanNotRun() throws Exception {
		this.mojo(this.folder.resolve("not-a-repository").toFile()).execute();
		String answer = this.answer();
		assertTrue(answer.startsWith("OFFICEBUILD_SECURITY {\"status\":\"not_scanned\",\"message\":"), answer);
	}

	private SecurityMojo mojo(File root) {
		SecurityMojo mojo = new SecurityMojo();
		mojo.root = root;
		mojo.setLog(new SystemStreamLog() {
			@Override
			public void info(CharSequence content) {
				SecurityMojoTest.this.infos.add(content.toString());
			}

			@Override
			public void warn(CharSequence content) {
				SecurityMojoTest.this.infos.add(content.toString());
			}
		});
		return mojo;
	}

	private String answer() {
		return this.infos.stream().filter((info) -> info.startsWith(SecurityMojo.ANSWER_LINE)).findFirst().orElseThrow();
	}

	private void git(String... arguments) throws Exception {
		List<String> command = new ArrayList<>(List.of("git"));
		command.addAll(List.of(arguments));
		assertEquals(0, new ProcessBuilder(command).directory(this.folder.toFile()).inheritIO().start().waitFor());
	}

}
