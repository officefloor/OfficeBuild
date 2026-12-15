package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the {@link Costs}.
 *
 * @author Daniel Sagenschneider
 */
public class CostsTest {

	private static final Instant NOW = Instant.parse("2026-12-15T09:00:00Z");

	@Test
	public void newSignUp() {
		assertTrue(Costs.isNewSignUp(
				"arn:aws:sts::060245184491:assumed-role/AccountFullAccessRole/24d8c478-f0c1-7089-7f93-6849edf13e27"));
		assertTrue(Costs.isNewSignUp("arn:aws-cn:sts::123456789012:assumed-role/AccountFullAccessRole/person"));
	}

	@Test
	public void notNewSignUp() {
		assertFalse(Costs.isNewSignUp("arn:aws:iam::123456789012:root"));
		assertFalse(Costs.isNewSignUp("arn:aws:iam::123456789012:user/administrator"));
		assertFalse(Costs.isNewSignUp("arn:aws:sts::123456789012:assumed-role/shop-narrow/officeassistant"));
		assertFalse(Costs.isNewSignUp("arn:aws:sts::123456789012:assumed-role/AccountFullAccessRoleOther/person"));
		assertFalse(Costs.isNewSignUp(null));
	}

	@Test
	public void billingPage() {
		Map<String, Object> costs = Costs.of("arn:aws:sts::123456789012:assumed-role/AccountFullAccessRole/person",
				NOW);
		assertEquals(Map.of("status", "billing_page", "address", "https://settings.aws.com/billing", "read",
				"2026-12-15T09:00:00Z"), costs);
	}

	@Test
	public void keptWhole(@TempDir Path folder) throws Exception {
		Path file = folder.resolve("settings/.officebuild/costs.json");
		Costs.keep(file, Costs.of("arn:aws:sts::123456789012:assumed-role/AccountFullAccessRole/person", NOW));
		assertEquals("{\"status\":\"billing_page\",\"address\":\"https://settings.aws.com/billing\","
				+ "\"read\":\"2026-12-15T09:00:00Z\"}", Files.readString(file));
		Costs.keep(file, Costs.of(null, NOW));
		assertEquals("{\"status\":\"not_read\",\"read\":\"2026-12-15T09:00:00Z\"}", Files.readString(file));
		try (var left = Files.list(file.getParent())) {
			assertEquals(1, left.count(), "Nothing left half written");
		}
	}

	@Test
	public void otherwiseNotRead() {
		assertEquals(Map.of("status", "not_read", "read", "2026-12-15T09:00:00Z"),
				Costs.of("arn:aws:iam::123456789012:user/administrator", NOW));
	}

}
