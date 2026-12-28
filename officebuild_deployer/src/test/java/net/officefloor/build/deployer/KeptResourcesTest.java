package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Tests {@link KeptResources}.
 *
 * @author Daniel Sagenschneider
 */
public class KeptResourcesTest {

	private static final ObjectMapper mapper = new ObjectMapper();

	private static final String KEPT = "\"Metadata\":{\"" + CloudFormationTemplate.KEPT_METADATA + "\":true}";

	private static final String POOL = "\"Pool\":{\"Type\":\"AWS::Cognito::UserPool\"," + KEPT
			+ ",\"DependsOn\":[\"Gone\",\"Table\"],\"Properties\":{\"UserPoolName\":\"shop-users\"}}";

	private static final String GROUP = "\"Group\":{\"Type\":\"AWS::Cognito::UserPoolGroup\"," + KEPT
			+ ",\"Properties\":{\"UserPoolId\":{\"Ref\":\"Pool\"},\"GroupName\":\"admin\"}}";

	private static final String CLIENT = "\"Client\":{\"Type\":\"AWS::Cognito::UserPoolClient\","
			+ "\"Properties\":{\"UserPoolId\":{\"Ref\":\"Pool\"}}}";

	private static final String TABLE = "\"Table\":{\"Type\":\"AWS::DynamoDB::Table\",\"Properties\":{}}";

	private static String template(String... resources) {
		return "{\"Resources\":{" + String.join(",", resources) + "}}";
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> resources(String templateBody) {
		return (Map<String, Object>) mapper.readValue(templateBody, Map.class).get("Resources");
	}

	@Test
	public void carriesForwardWhatIsKept() {
		List<String> carried = new ArrayList<>();
		String deployed = template(POOL, GROUP, CLIENT, TABLE);
		Map<String, Object> resources = resources(
				KeptResources.carryForward("main", template(TABLE), deployed, carried));
		assertEquals(List.of("Pool", "Group"), carried, "Kept, with the group of people in it");
		assertTrue(resources.containsKey("Table"));
		assertFalse(resources.containsKey("Client"), "Not kept, so removed with its component");
		assertEquals(resources(deployed).get("Group"), resources.get("Group"), "As it was deployed");
		assertEquals(List.of("Table"), ((Map<?, ?>) resources.get("Pool")).get("DependsOn"),
				"Needs nothing gone, as it already exists");
	}

	@Test
	public void unchangedWithNothingToCarry() {
		List<String> carried = new ArrayList<>();
		String template = template(TABLE);
		assertSame(template, KeptResources.carryForward("main", template, null, carried), "A new stack");
		assertSame(template, KeptResources.carryForward("main", template, template(CLIENT, TABLE), carried),
				"Nothing kept");
		String again = template(POOL, GROUP, TABLE);
		assertSame(again, KeptResources.carryForward("main", again, template(POOL, GROUP, TABLE), carried),
				"Still in the template, so as the component gives it now");
		assertEquals(List.of(), carried);
	}

	@Test
	public void keptMayNeedOnlyWhatIsStillThere() {
		String needsClient = "\"Kept\":{\"Type\":\"AWS::SSM::Parameter\"," + KEPT
				+ ",\"Properties\":{\"Value\":{\"Fn::Sub\":\"${Client}-${AWS::Region}\"}}}";
		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> KeptResources.carryForward("main", template(TABLE), template(needsClient, CLIENT, TABLE),
						new ArrayList<>()));
		assertEquals("In stack main, Kept is kept, but needs Client, which is no longer there", failure.getMessage());
	}

}
