package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.officefloor.cloud.cloudformation.ApplicationAssembly;
import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.FrontDoor;
import net.officefloor.cloud.cloudformation.WebAcl;
import software.amazon.awssdk.services.pricingplanmanager.model.Status;
import software.amazon.awssdk.services.pricingplanmanager.model.SubscriptionSummary;
import software.amazon.awssdk.services.wafv2.model.ByteMatchStatement;
import software.amazon.awssdk.services.wafv2.model.Rule;
import software.amazon.awssdk.services.wafv2.model.Wafv2Exception;
import software.amazon.awssdk.services.wafv2.model.CreateWebAclRequest;

/**
 * Tests {@link EdgeParts} with the templates OfficeCloud writes, against
 * {@link FakeEdge}.
 *
 * @author Daniel Sagenschneider
 */
public class EdgePartsTest {

	private static final String APPLICATION = "shop";

	private static final String DISTRIBUTION = "arn:aws:cloudfront::" + FakeEdge.ACCOUNT + ":distribution/E123";

	@TempDir
	Path directory;

	private final FakeEdge aws = new FakeEdge();

	/**
	 * What the application is made with.
	 */
	private interface Describe {
		void describe(CloudFormationTemplate template, FrontDoor frontDoor);
	}

	/**
	 * Deploys both stacks' parts, as the deployer does.
	 *
	 * @return Outputs of the first.
	 */
	private Map<String, String> deploy(Describe describe) throws Exception {
		CloudFormationTemplate template = new CloudFormationTemplate();
		FrontDoor frontDoor = FrontDoor.of(template);
		frontDoor.addApi("Api", Map.of("DomainName", "api.example.com"), List.of("/api/*"));
		describe.describe(template, frontDoor);
		template.complete();
		Path written = this.directory.resolve("deployment");
		ApplicationAssembly.write(template, List.of("app"), written);
		EdgeParts parts = this.aws.parts();
		Map<String, String> first = null;
		for (Manifest.Stack stack : Manifest.read(written).stacks) {
			if (FrontDoor.EDGE_FIRST_STACK.equals(stack.key)) {
				first = parts.deploy(APPLICATION, stack.key, stack.templateBody, Map.of());
			} else if (FrontDoor.EDGE_LAST_STACK.equals(stack.key)) {
				Map<String, String> inputs = new java.util.HashMap<>();
				for (Map<String, String> input : stack.inputs) {
					inputs.put(input.get("Parameter"), FrontDoor.DISTRIBUTION_ID_OUTPUT.equals(input.get("Output"))
							? "E123"
							: first.get(input.get("Output")));
				}
				assertEquals(Map.of(), parts.deploy(APPLICATION, stack.key, stack.templateBody, inputs),
						"The alerts topic is left out");
				parts.removeUnusedCertificates(APPLICATION, first.get(FrontDoor.CERTIFICATE_ARN_OUTPUT));
			}
		}
		return first;
	}

	private static void signIn(CloudFormationTemplate template) {
		WebAcl.of(template).rateLimit("SignIn", 100, "POST", List.of("/auth/login"));
	}

	@Test
	public void makesThenKeepsAsIs() throws Exception {
		this.aws.conflicts = 1;
		Map<String, String> outputs = this.deploy((template, frontDoor) -> signIn(template));

		// The firewall, as the stack would name it, with the free plan's one rule
		String arn = this.aws.firewalls.get("shop-edgefirst").arn();
		assertEquals(Map.of(FrontDoor.WEB_ACL_ARN_OUTPUT, arn), outputs);
		Rule rule = this.aws.firewalls.get("shop-edgefirst").rules().get(0);
		assertEquals(WebAcl.ADDRESS_RULE, rule.name());
		assertEquals(Long.valueOf(WebAcl.ADDRESS_RATE_LIMIT), rule.statement().rateBasedStatement().limit());
		assertTrue(rule.action().block() != null, "Blocks");

		// The plan, holding both, waited for
		assertEquals(Set.of(DISTRIBUTION, arn), Set.copyOf(this.aws.plans.get(0).resourceArns()));
		assertEquals(Status.ACTIVE, this.aws.plans.get(0).status());
		assertEquals(List.of("create firewall", "create plan FREE"), this.aws.changes);

		// Again, so nothing changes
		assertEquals(outputs, this.deploy((template, frontDoor) -> signIn(template)));
		assertEquals(List.of("create firewall", "create plan FREE"), this.aws.changes);
	}

	@Test
	public void updatesFirewallAndEndsPlan() throws Exception {
		this.deploy((template, frontDoor) -> {
		});
		this.aws.changes.clear();

		// No plan, so rules may match on the request
		this.deploy((template, frontDoor) -> {
			signIn(template);
			frontDoor.plan(FrontDoor.Plan.NONE);
		});
		assertEquals(List.of("update firewall", "cancel plan"), this.aws.changes);
		assertTrue(this.aws.plans.isEmpty(), "Waited for its end");
		ByteMatchStatement method = this.aws.firewalls.get("shop-edgefirst").rules().get(0).statement()
				.rateBasedStatement().scopeDownStatement().andStatement().statements().get(0).byteMatchStatement();
		assertEquals("POST", method.searchString().asUtf8String());
		assertTrue(method.fieldToMatch().method() != null);
	}

	@Test
	public void keepsPlanThePersonPaysFor() throws Exception {
		Map<String, String> outputs = this.deploy((template, frontDoor) -> {
		});
		this.aws.plans.replaceAll((plan) -> plan.toBuilder().planTier("PRO").build());
		this.aws.changes.clear();
		this.deploy((template, frontDoor) -> {
		});
		this.deploy((template, frontDoor) -> frontDoor.plan(FrontDoor.Plan.NONE));
		assertEquals(List.of(), this.aws.changes);

		// Removing says it ends with the month
		TakeDown.Part plan = this.aws.parts().find(APPLICATION).get(0);
		assertEquals(EdgeParts.PLAN, plan.kind());
		IllegalStateException ex = assertThrows(IllegalStateException.class, () -> this.aws.parts().remove(plan));
		assertTrue(ex.getMessage().contains("end of the month"), ex.getMessage());
		assertTrue(outputs.containsKey(FrontDoor.WEB_ACL_ARN_OUTPUT));
	}

	@Test
	public void certificateOfDomain() throws Exception {

		// Asked for, and shown to be the person's by a record of its hosted zone
		Map<String, String> first = this.deploy(
				(template, frontDoor) -> frontDoor.domain(FrontDoor.Domain.parse("shop.example.com", "Z123")));
		String arn = first.get(FrontDoor.CERTIFICATE_ARN_OUTPUT);
		assertEquals(APPLICATION, this.aws.certificateTags.get(arn));
		assertEquals("Z123", this.aws.records.get(0).hostedZoneId());
		assertEquals("_check.shop.example.com",
				this.aws.records.get(0).changeBatch().changes().get(0).resourceRecordSet().name());

		// Kept while the domain is
		assertEquals(first, this.deploy(
				(template, frontDoor) -> frontDoor.domain(FrontDoor.Domain.parse("shop.example.com", "Z123"))));
		assertEquals(1, this.aws.certificates.size());

		// Another application's, and the person's, are left on changing domain
		this.aws.certificates.put("arn:person", this.aws.certificates.get(arn));
		this.aws.certificates.put("arn:other", this.aws.certificates.get(arn));
		this.aws.certificateTags.put("arn:other", "shop-admin");
		this.aws.inUse = 2;
		Map<String, String> changed = this.deploy(
				(template, frontDoor) -> frontDoor.domain(FrontDoor.Domain.parse("new.example.com", "Z456")));
		assertEquals(Set.of("arn:person", "arn:other", changed.get(FrontDoor.CERTIFICATE_ARN_OUTPUT)),
				this.aws.certificates.keySet());
	}

	@Test
	public void removesOnlyItsOwn() throws Exception {
		this.deploy((template, frontDoor) -> frontDoor.domain(FrontDoor.Domain.parse("shop.example.com", "Z123")));
		this.aws.plans.add(SubscriptionSummary.builder().arn("arn:other-plan").planTier("FREE").status(Status.ACTIVE)
				.resourceArns("arn:other").eTag("1").build());
		this.aws.changes.clear();
		this.aws.inUse = 2;

		List<TakeDown.Part> found = this.aws.parts().find(APPLICATION);
		assertEquals(List.of(EdgeParts.PLAN, EdgeParts.FIREWALL, EdgeParts.CERTIFICATE),
				found.stream().map(TakeDown.Part::kind).toList(), "The plan first");
		for (TakeDown.Part part : found) {
			this.aws.parts().remove(part);
			this.aws.parts().remove(part); // again, as if already removed
		}
		assertEquals(List.of("cancel plan", "delete firewall", "delete certificate"),
				this.aws.changes.stream().distinct().toList());
		assertEquals(List.of("arn:other-plan"), this.aws.plans.stream().map(SubscriptionSummary::arn).toList());
		assertEquals(List.of(), this.aws.parts().find(APPLICATION));
	}

	@Test
	public void failsOnWhatItCanNotMake() {
		String queue = "{\"Resources\":{\"Queue\":{\"Type\":\"AWS::SQS::Queue\"}}}";
		assertTrue(assertThrows(IllegalStateException.class,
				() -> this.aws.parts().deploy(APPLICATION, FrontDoor.EDGE_FIRST_STACK, queue, Map.of())).getMessage()
				.contains("AWS::SQS::Queue"));
		assertTrue(assertThrows(IllegalStateException.class,
				() -> EdgeParts.populate(CreateWebAclRequest.builder(), Map.of("Unknown", "value"))).getMessage()
				.contains("Unknown"));
	}

	@Test
	public void knowsTheOrganisationRefused() {
		assertTrue(EdgeParts.isRefusedByOrganisation((Wafv2Exception) Wafv2Exception.builder()
				.message("not authorized to perform: x with an explicit deny in a service control policy: arn").build()));
		assertFalse(EdgeParts.isRefusedByOrganisation((Wafv2Exception) Wafv2Exception.builder()
				.message("not authorized to perform: x because no identity-based policy allows it").build()));
	}

}
