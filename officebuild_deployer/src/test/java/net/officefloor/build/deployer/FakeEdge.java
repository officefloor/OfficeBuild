package net.officefloor.build.deployer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.*;
import software.amazon.awssdk.services.pricingplanmanager.PricingPlanManagerClient;
import software.amazon.awssdk.services.pricingplanmanager.model.CancelSubscriptionRequest;
import software.amazon.awssdk.services.pricingplanmanager.model.CancelSubscriptionResponse;
import software.amazon.awssdk.services.pricingplanmanager.model.ScheduledChangeType;
import software.amazon.awssdk.services.pricingplanmanager.model.ConflictException;
import software.amazon.awssdk.services.pricingplanmanager.model.CreateSubscriptionRequest;
import software.amazon.awssdk.services.pricingplanmanager.model.CreateSubscriptionResponse;
import software.amazon.awssdk.services.pricingplanmanager.model.ListSubscriptionsRequest;
import software.amazon.awssdk.services.pricingplanmanager.model.ListSubscriptionsResponse;
import software.amazon.awssdk.services.pricingplanmanager.model.Status;
import software.amazon.awssdk.services.pricingplanmanager.model.SubscriptionSummary;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ChangeResourceRecordSetsRequest;
import software.amazon.awssdk.services.route53.model.ChangeResourceRecordSetsResponse;
import software.amazon.awssdk.services.wafv2.Wafv2Client;
import software.amazon.awssdk.services.wafv2.model.*;

/**
 * Stands in for the services of <code>us-east-1</code> AWS Emulator does not
 * have, answering as AWS did when tried on 2 January 2027: a plan takes a while
 * to be in place and to end, and a firewall is in use until its distribution
 * is gone.
 *
 * @author Daniel Sagenschneider
 */
class FakeEdge {

	static final String ACCOUNT = "123456789012";

	final List<String> progress = new ArrayList<>();

	/**
	 * Calls changing anything, in order.
	 */
	final List<String> changes = new ArrayList<>();

	final Map<String, WebACL> firewalls = new LinkedHashMap<>();

	final Map<String, CertificateDetail> certificates = new LinkedHashMap<>();

	final Map<String, String> certificateTags = new LinkedHashMap<>();

	final List<ChangeResourceRecordSetsRequest> records = new ArrayList<>();

	final List<SubscriptionSummary> plans = new ArrayList<>();

	/**
	 * Times deleting is refused, as still in use.
	 */
	int inUse = 0;

	/**
	 * Times changing a plan is refused, as it is changing already.
	 */
	int conflicts = 0;

	private int lock = 0;

	EdgeParts parts() {
		return new EdgeParts(this.waf, this.acm, this.plan, this.route53, () -> ACCOUNT, this.progress::add,
				Duration.ofMillis(1), Duration.ofSeconds(5));
	}

	private final Wafv2Client waf = new Wafv2Client() {

		@Override
		public CreateWebAclResponse createWebACL(CreateWebAclRequest request) {
			FakeEdge.this.changes.add("create firewall");
			String arn = "arn:aws:wafv2:us-east-1:" + ACCOUNT + ":global/webacl/" + request.name() + "/id-1";
			FakeEdge.this.firewalls.put(request.name(),
					WebACL.builder().name(request.name()).id("id-1").arn(arn).defaultAction(request.defaultAction())
							.visibilityConfig(request.visibilityConfig()).rules(request.rules()).build());
			return CreateWebAclResponse.builder().summary((summary) -> summary.name(request.name()).arn(arn)).build();
		}

		@Override
		public ListWebAcLsResponse listWebACLs(ListWebAcLsRequest request) {
			if (request.scope() != Scope.CLOUDFRONT) {
				throw new IllegalStateException("Only CloudFront's");
			}
			List<WebACLSummary> all = FakeEdge.this.firewalls.values().stream().map((acl) -> WebACLSummary.builder()
					.name(acl.name()).id(acl.id()).arn(acl.arn()).lockToken("lock-" + FakeEdge.this.lock).build())
					.toList();
			return ListWebAcLsResponse.builder().webACLs(all).build();
		}

		@Override
		public GetWebAclResponse getWebACL(GetWebAclRequest request) {
			return GetWebAclResponse.builder().webACL(FakeEdge.this.firewalls.get(request.name()))
					.lockToken("lock-" + FakeEdge.this.lock).build();
		}

		@Override
		public UpdateWebAclResponse updateWebACL(UpdateWebAclRequest request) {
			this.checkLock(request.lockToken());
			FakeEdge.this.changes.add("update firewall");
			FakeEdge.this.firewalls.computeIfPresent(request.name(),
					(name, acl) -> acl.toBuilder().rules(request.rules()).defaultAction(request.defaultAction()).build());
			return UpdateWebAclResponse.builder().build();
		}

		@Override
		public DeleteWebAclResponse deleteWebACL(DeleteWebAclRequest request) {
			if (FakeEdge.this.inUse-- > 0) {
				throw WafAssociatedItemException.builder().message("In use").build();
			}
			this.checkLock(request.lockToken());
			FakeEdge.this.changes.add("delete firewall");
			FakeEdge.this.firewalls.remove(request.name());
			return DeleteWebAclResponse.builder().build();
		}

		private void checkLock(String token) {
			if (!("lock-" + FakeEdge.this.lock).equals(token)) {
				throw WafOptimisticLockException.builder().message("Changed").build();
			}
			FakeEdge.this.lock++;
		}

		@Override
		public String serviceName() {
			return "wafv2";
		}

		@Override
		public void close() {
		}
	};

	private final AcmClient acm = new AcmClient() {

		@Override
		public RequestCertificateResponse requestCertificate(RequestCertificateRequest request) {
			FakeEdge.this.changes.add("request certificate " + request.domainName());
			String arn = "arn:aws:acm:us-east-1:" + ACCOUNT + ":certificate/" + FakeEdge.this.certificates.size();
			FakeEdge.this.certificates.put(arn,
					CertificateDetail.builder().certificateArn(arn).domainName(request.domainName())
							.status(CertificateStatus.PENDING_VALIDATION)
							.domainValidationOptions((option) -> option.domainName(request.domainName())
									.resourceRecord((record) -> record.name("_check." + request.domainName())
											.type("CNAME").value("_proof.acm-validations.aws")))
							.build());
			FakeEdge.this.certificateTags.put(arn, request.tags().get(0).value());
			return RequestCertificateResponse.builder().certificateArn(arn).build();
		}

		@Override
		public DescribeCertificateResponse describeCertificate(DescribeCertificateRequest request) {
			return DescribeCertificateResponse.builder()
					.certificate(FakeEdge.this.certificates.get(request.certificateArn())).build();
		}

		@Override
		public ListCertificatesResponse listCertificates(ListCertificatesRequest request) {
			return ListCertificatesResponse.builder().certificateSummaryList(FakeEdge.this.certificates.keySet().stream()
					.map((arn) -> CertificateSummary.builder().certificateArn(arn).build()).toList()).build();
		}

		@Override
		public ListTagsForCertificateResponse listTagsForCertificate(ListTagsForCertificateRequest request) {
			String application = FakeEdge.this.certificateTags.get(request.certificateArn());
			return ListTagsForCertificateResponse.builder()
					.tags((application == null) ? List.of()
							: List.of(software.amazon.awssdk.services.acm.model.Tag.builder()
									.key(EdgeParts.APPLICATION_TAG).value(application).build()))
					.build();
		}

		@Override
		public DeleteCertificateResponse deleteCertificate(DeleteCertificateRequest request) {
			if (FakeEdge.this.inUse-- > 0) {
				throw ResourceInUseException.builder().message("In use").build();
			}
			FakeEdge.this.changes.add("delete certificate");
			FakeEdge.this.certificates.remove(request.certificateArn());
			return DeleteCertificateResponse.builder().build();
		}

		@Override
		public String serviceName() {
			return "acm";
		}

		@Override
		public void close() {
		}
	};

	private final Route53Client route53 = new Route53Client() {

		@Override
		public ChangeResourceRecordSetsResponse changeResourceRecordSets(ChangeResourceRecordSetsRequest request) {
			FakeEdge.this.records.add(request);
			FakeEdge.this.certificates.replaceAll(
					(arn, detail) -> (detail.status() == CertificateStatus.PENDING_VALIDATION)
							? detail.toBuilder().status(CertificateStatus.ISSUED).build()
							: detail);
			return ChangeResourceRecordSetsResponse.builder().build();
		}

		@Override
		public String serviceName() {
			return "route53";
		}

		@Override
		public void close() {
		}
	};

	private final PricingPlanManagerClient plan = new PricingPlanManagerClient() {

		private int version = 0;

		@Override
		public CreateSubscriptionResponse createSubscription(CreateSubscriptionRequest request) {
			this.conflict();
			FakeEdge.this.changes.add("create plan " + request.planTier());
			FakeEdge.this.plans.add(SubscriptionSummary.builder()
					.arn("arn:aws:pricingplanmanager::" + ACCOUNT + ":subscription:sub_" + this.version)
					.planFamily(request.planFamily()).planTier(request.planTier()).status(Status.SYNC_IN_PROGRESS)
					.resourceArns(request.resourceArns()).eTag(String.valueOf(this.version)).build());
			return CreateSubscriptionResponse.builder().build();
		}

		/**
		 * Each look moves the plan on once: in place, or ended.
		 */
		@Override
		public ListSubscriptionsResponse listSubscriptions(ListSubscriptionsRequest request) {
			List<SubscriptionSummary> now = List.copyOf(FakeEdge.this.plans);
			FakeEdge.this.plans.removeIf((plan) -> (plan.scheduledChange() != null) && "FREE".equals(plan.planTier()));
			FakeEdge.this.plans.replaceAll((plan) -> plan.toBuilder()
					.status((plan.status() == Status.SYNC_IN_PROGRESS) ? Status.ACTIVE : plan.status()).build());
			return ListSubscriptionsResponse.builder().subscriptionSummaries(now).build();
		}

		@Override
		public CancelSubscriptionResponse cancelSubscription(CancelSubscriptionRequest request) {
			this.conflict();
			FakeEdge.this.plans.replaceAll((plan) -> {
				if (!plan.arn().equals(request.arn())) {
					return plan;
				} else if (!plan.eTag().equals(request.ifMatch())) {
					throw new IllegalStateException("Changed");
				}
				FakeEdge.this.changes.add("cancel plan");
				return plan.toBuilder().scheduledChange((change) -> change.changeType(ScheduledChangeType.CANCELLATION)).build();
			});
			return CancelSubscriptionResponse.builder().build();
		}

		private void conflict() {
			if (FakeEdge.this.conflicts-- > 0) {
				throw ConflictException.builder().message("Changing already").build();
			}
			this.version++;
		}

		@Override
		public String serviceName() {
			return "pricingplanmanager";
		}

		@Override
		public void close() {
		}
	};

}
