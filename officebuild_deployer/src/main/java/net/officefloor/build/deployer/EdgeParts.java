package net.officefloor.build.deployer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.officefloor.cloud.cloudformation.CloudFormationTemplate;
import net.officefloor.cloud.cloudformation.FrontDoor;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.SdkField;
import software.amazon.awssdk.core.SdkPojo;
import software.amazon.awssdk.core.protocol.MarshallingType;
import software.amazon.awssdk.core.traits.ListTrait;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.CertificateDetail;
import software.amazon.awssdk.services.acm.model.CertificateStatus;
import software.amazon.awssdk.services.acm.model.DomainValidation;
import software.amazon.awssdk.services.acm.model.ResourceInUseException;
import software.amazon.awssdk.services.acm.model.ResourceRecord;
import software.amazon.awssdk.services.acm.model.ValidationMethod;
import software.amazon.awssdk.services.pricingplanmanager.PricingPlanManagerClient;
import software.amazon.awssdk.services.pricingplanmanager.model.ConflictException;
import software.amazon.awssdk.services.pricingplanmanager.model.Status;
import software.amazon.awssdk.services.pricingplanmanager.model.SubscriptionSummary;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.wafv2.Wafv2Client;
import software.amazon.awssdk.services.wafv2.model.CreateWebAclRequest;
import software.amazon.awssdk.services.wafv2.model.GetWebAclResponse;
import software.amazon.awssdk.services.wafv2.model.Scope;
import software.amazon.awssdk.services.wafv2.model.UpdateWebAclRequest;
import software.amazon.awssdk.services.wafv2.model.WafAssociatedItemException;
import software.amazon.awssdk.services.wafv2.model.WafNonexistentItemException;
import software.amazon.awssdk.services.wafv2.model.WafOptimisticLockException;
import software.amazon.awssdk.services.wafv2.model.WafUnavailableEntityException;
import software.amazon.awssdk.services.wafv2.model.WebACLSummary;
import software.amazon.awssdk.utils.builder.SdkBuilder;
import tools.jackson.databind.ObjectMapper;

/**
 * <p>
 * The parts of an application that CloudFront takes only from
 * <code>us-east-1</code>, made by calling each service rather than through
 * CloudFormation: the firewall, the certificate of the application's own
 * domain, and CloudFront's plan.
 * <p>
 * An account from AWS's new sign up is refused CloudFormation in
 * <code>us-east-1</code> by its organisation's policy, though it may use these
 * services there. An application whose stacks are already there keeps them.
 * <p>
 * What to make is read from the templates of the same stacks, so is described
 * once, by OfficeCloud. The alarm on requests and its topic are left out, as
 * the same policy refuses them.
 *
 * @author Daniel Sagenschneider
 */
class EdgeParts {

	private static final ObjectMapper mapper = new ObjectMapper();

	static final Region REGION = Region.of(CloudFormationTemplate.US_EAST_1);

	static final String FIREWALL = "firewall";

	static final String CERTIFICATE = "certificate";

	static final String PLAN = "plan";

	/**
	 * Tag of a certificate naming the application it was made for, so a
	 * certificate the person made is never taken as the application's.
	 */
	static final String APPLICATION_TAG = "officebuild:application";

	private static final String FREE = "FREE";

	/**
	 * Left out, as the organisation's policy refuses them.
	 */
	private static final List<String> LEFT_OUT = List.of("AWS::SNS::Topic", "AWS::CloudWatch::Alarm");

	private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]+)\\}");

	private final Wafv2Client waf;

	private final AcmClient acm;

	private final PricingPlanManagerClient plans;

	private final Route53Client route53;

	private final Supplier<String> account;

	private final Consumer<String> progress;

	private final Duration pollInterval;

	private final Duration timeout;

	/**
	 * Instantiate.
	 *
	 * @param waf          {@link Wafv2Client} of {@link #REGION}.
	 * @param acm          {@link AcmClient} of {@link #REGION}.
	 * @param plans        {@link PricingPlanManagerClient} of {@link #REGION}.
	 * @param route53      {@link Route53Client}.
	 * @param account      Obtains the AWS account's id.
	 * @param progress     Receives what is being done.
	 * @param pollInterval How often to check on what AWS is doing.
	 * @param timeout      Longest to wait for AWS.
	 */
	EdgeParts(Wafv2Client waf, AcmClient acm, PricingPlanManagerClient plans, Route53Client route53,
			Supplier<String> account, Consumer<String> progress, Duration pollInterval, Duration timeout) {
		this.waf = waf;
		this.acm = acm;
		this.plans = plans;
		this.route53 = route53;
		this.account = account;
		this.progress = progress;
		this.pollInterval = pollInterval;
		this.timeout = timeout;
	}

	/**
	 * Obtains the {@link EdgeParts} of AWS.
	 */
	static EdgeParts of(AwsAccess access, Consumer<String> progress, Duration pollInterval, Duration timeout) {
		return new EdgeParts(access.configure(Wafv2Client.builder(), REGION).build(),
				access.configure(AcmClient.builder(), REGION).build(),
				access.configure(PricingPlanManagerClient.builder(), REGION).build(),
				access.configure(Route53Client.builder(), REGION).build(), () -> {
					try (var sts = access.configure(software.amazon.awssdk.services.sts.StsClient.builder(), REGION)
							.build()) {
						return sts.getCallerIdentity().account();
					}
				}, progress, pollInterval, timeout);
	}

	/**
	 * Indicates whether the stack is one of those of {@link #REGION}.
	 *
	 * @param stackKey Key of the stack.
	 * @return <code>true</code> if so.
	 */
	static boolean isEdge(String stackKey) {
		return FrontDoor.EDGE_FIRST_STACK.equals(stackKey) || FrontDoor.EDGE_LAST_STACK.equals(stackKey);
	}

	/**
	 * Indicates whether the organisation's policy refused the call, which no
	 * right given in the account changes.
	 *
	 * @param ex {@link AwsServiceException}.
	 * @return <code>true</code> if so.
	 */
	static boolean isRefusedByOrganisation(AwsServiceException ex) {
		return String.valueOf(ex.getMessage()).contains("service control policy");
	}

	/*
	 * ============================ Deploying ============================
	 */

	/**
	 * Makes, or brings up to date, the parts of a stack.
	 *
	 * @param application  Name of the application.
	 * @param stackKey     Key of the stack.
	 * @param templateBody Template of the stack.
	 * @param inputs       Value of each parameter of the template.
	 * @return Outputs, as the stack would give.
	 * @throws Exception If fails to make a part.
	 */
	@SuppressWarnings("unchecked")
	Map<String, String> deploy(String application, String stackKey, String templateBody, Map<String, String> inputs)
			throws Exception {
		Map<String, Object> template = mapper.readValue(templateBody, Map.class);
		Values values = new Values(Deployer.stackName(application, stackKey), inputs);
		boolean isPlan = false;
		for (Map.Entry<String, Object> entry : ((Map<String, Object>) template.getOrDefault("Resources", Map.of()))
				.entrySet()) {
			Map<String, Object> resource = (Map<String, Object>) entry.getValue();
			String type = (String) resource.get("Type");
			if (LEFT_OUT.contains(type)) {
				continue;
			}
			Map<String, Object> properties = (Map<String, Object>) values
					.resolve(resource.getOrDefault("Properties", Map.of()));
			String arn = switch (type) {
			case "AWS::WAFv2::WebACL" -> this.deployFirewall(properties);
			case "AWS::CertificateManager::Certificate" -> this.deployCertificate(application, properties);
			case "AWS::PricingPlanManager::Subscription" -> {
				isPlan = true;
				yield this.deployPlan(properties);
			}
			default -> throw new IllegalStateException(
					entry.getKey() + " of " + stackKey + " is " + type + ", which can not be made without a stack");
			};
			values.made.put(entry.getKey(), arn);
		}

		// No plan any more
		if (FrontDoor.EDGE_LAST_STACK.equals(stackKey) && !isPlan) {
			this.endFreePlan(application);
		}

		// Outputs of what was made
		Map<String, String> outputs = new LinkedHashMap<>();
		for (Map.Entry<String, Object> output : ((Map<String, Object>) template.getOrDefault("Outputs", Map.of()))
				.entrySet()) {
			Object value = ((Map<String, Object>) output.getValue()).get("Value");
			if (!values.isLeftOut(value, template)) {
				outputs.put(output.getKey(), String.valueOf(values.resolve(value)));
			}
		}
		return outputs;
	}

	/**
	 * Removes the application's certificates the deployment no longer uses, once
	 * the distribution is no longer given them, such as on changing domain.
	 *
	 * @param application Name of the application.
	 * @param used        ARN of the certificate in use, or <code>null</code>.
	 * @throws Exception If fails.
	 */
	void removeUnusedCertificates(String application, String used) throws Exception {
		for (TakeDown.Part certificate : this.findCertificates(application)) {
			if (!certificate.name().equals(used)) {
				this.remove(certificate);
			}
		}
	}

	private String deployFirewall(Map<String, Object> properties) throws Exception {
		String name = (String) properties.get("Name");
		WebACLSummary existing = this.firewall(name).orElse(null);
		if (existing == null) {
			this.progress.accept("Making the firewall " + name);
			CreateWebAclRequest.Builder create = CreateWebAclRequest.builder();
			populate(create, properties);
			return this.waf.createWebACL(create.build()).summary().arn();
		}

		// Only if changed
		Map<String, Object> changes = new LinkedHashMap<>(properties);
		UpdateWebAclRequest.Builder update = UpdateWebAclRequest.builder();
		populate(update, changes);
		update.id(existing.id());
		UpdateWebAclRequest wanted = update.build();
		this.retry("the firewall " + name + " to be changed", () -> {
			GetWebAclResponse current = this.waf
					.getWebACL((request) -> request.name(name).scope(Scope.CLOUDFRONT).id(existing.id()));
			if (wanted.defaultAction().equals(current.webACL().defaultAction())
					&& wanted.visibilityConfig().equals(current.webACL().visibilityConfig())
					&& wanted.rules().equals(current.webACL().rules())) {
				this.progress.accept("Firewall " + name + " is unchanged");
				return;
			}
			this.progress.accept("Updating the firewall " + name);
			this.waf.updateWebACL(wanted.toBuilder().lockToken(current.lockToken()).build());
		}, WafOptimisticLockException.class, WafUnavailableEntityException.class);
		return existing.arn();
	}

	private Optional<WebACLSummary> firewall(String name) {
		String marker = null;
		do {
			String next = marker;
			var page = this.waf.listWebACLs((request) -> request.scope(Scope.CLOUDFRONT).limit(100).nextMarker(next));
			for (WebACLSummary summary : page.webACLs()) {
				if (name.equals(summary.name())) {
					return Optional.of(summary);
				}
			}
			marker = page.webACLs().isEmpty() ? null : page.nextMarker();
		} while (marker != null);
		return Optional.empty();
	}

	@SuppressWarnings("unchecked")
	private String deployCertificate(String application, Map<String, Object> properties) throws Exception {
		String domain = (String) properties.get("DomainName");
		String hostedZone = (String) ((List<Map<String, Object>>) properties.get("DomainValidationOptions")).get(0)
				.get("HostedZoneId");

		// The one made before, unless it can no longer be used
		String arn = null;
		for (TakeDown.Part certificate : this.findCertificates(application)) {
			CertificateDetail detail = this.certificate(certificate.name());
			if (domain.equals(detail.domainName()) && ((detail.status() == CertificateStatus.ISSUED)
					|| (detail.status() == CertificateStatus.PENDING_VALIDATION))) {
				arn = certificate.name();
				break;
			}
		}
		if (arn == null) {
			this.progress.accept("Asking for the certificate of " + domain);
			arn = this.acm.requestCertificate((request) -> request.domainName(domain)
					.validationMethod(ValidationMethod.DNS)
					.tags((tag) -> tag.key(APPLICATION_TAG).value(application))).certificateArn();
		}

		// Shown to be the person's by a record in its hosted zone
		String certificateArn = arn;
		long end = System.currentTimeMillis() + this.timeout.toMillis();
		boolean isRecorded = false;
		while (System.currentTimeMillis() < end) {
			CertificateDetail detail = this.certificate(certificateArn);
			if (detail.status() == CertificateStatus.ISSUED) {
				return certificateArn;
			} else if (detail.status() != CertificateStatus.PENDING_VALIDATION) {
				throw new IllegalStateException("The certificate of " + domain + " was not given: "
						+ detail.statusAsString() + " " + detail.failureReasonAsString());
			}
			ResourceRecord record = detail.domainValidationOptions().stream().map(DomainValidation::resourceRecord)
					.filter((value) -> value != null).findFirst().orElse(null);
			if (!isRecorded && (record != null)) {
				this.progress.accept("Waiting for AWS to check " + domain);
				this.route53.changeResourceRecordSets((request) -> request.hostedZoneId(hostedZone)
						.changeBatch((batch) -> batch.changes((change) -> change.action(ChangeAction.UPSERT)
								.resourceRecordSet((set) -> set.name(record.name()).type(RRType.CNAME).ttl(300L)
										.resourceRecords((value) -> value.value(record.value()))))));
				isRecorded = true;
			}
			Thread.sleep(this.pollInterval.toMillis());
		}
		throw new IllegalStateException("The certificate of " + domain + " was not given in time. Check the domain's"
				+ " name servers are those of its hosted zone");
	}

	private CertificateDetail certificate(String arn) {
		return this.acm.describeCertificate((request) -> request.certificateArn(arn)).certificate();
	}

	@SuppressWarnings("unchecked")
	private String deployPlan(Map<String, Object> properties) throws Exception {
		List<String> resources = (List<String>) properties.get("ResourceArns");
		SubscriptionSummary existing = this.plan(resources).orElse(null);
		if ((existing != null) && (existing.scheduledChange() == null) && (existing.status() != Status.FAILED)) {
			// Whichever the person is on, as they may have moved to a larger one
			this.awaitPlan(resources);
			this.progress.accept("CloudFront's plan is unchanged");
			return existing.arn();
		} else if (existing != null) {
			this.endPlan(existing, resources);
		}
		this.progress.accept("Adding CloudFront's " + String.valueOf(properties.get("PlanTier")).toLowerCase() + " plan");
		this.retry("CloudFront's plan to be added", () -> this.plans
				.createSubscription((request) -> request.planFamily((String) properties.get("PlanFamily"))
						.planTier((String) properties.get("PlanTier")).resourceArns(resources)),
				ConflictException.class);
		return this.awaitPlan(resources);
	}

	/**
	 * Waits for AWS to put the plan in place.
	 *
	 * @return ARN of the plan.
	 */
	private String awaitPlan(List<String> resources) throws Exception {
		long end = System.currentTimeMillis() + this.timeout.toMillis();
		while (System.currentTimeMillis() < end) {
			SubscriptionSummary plan = this.plan(resources).orElse(null);
			if (plan != null) {
				if (plan.status() == Status.ACTIVE) {
					return plan.arn();
				} else if (plan.status() != Status.SYNC_IN_PROGRESS) {
					throw new IllegalStateException(
							"CloudFront's plan is " + plan.statusAsString() + ": " + plan.statusReason());
				}
			}
			Thread.sleep(this.pollInterval.toMillis());
		}
		throw new IllegalStateException("CloudFront's plan was not in place in time");
	}

	/**
	 * Finds the plan holding any of the resources.
	 */
	private Optional<SubscriptionSummary> plan(Collection<String> resourceArns) {
		String token = null;
		do {
			String next = token;
			var page = this.plans.listSubscriptions((request) -> request.nextToken(next));
			for (SubscriptionSummary plan : page.subscriptionSummaries()) {
				if (plan.resourceArns().stream().anyMatch(resourceArns::contains)) {
					return Optional.of(plan);
				}
			}
			token = page.nextToken();
		} while (token != null);
		return Optional.empty();
	}

	/**
	 * Ends the free plan once the application is to have none. A plan the person
	 * pays for is theirs to end.
	 */
	private void endFreePlan(String application) throws Exception {
		Optional<WebACLSummary> firewall = this.firewall(firewallName(application));
		if (firewall.isPresent()) {
			List<String> resources = List.of(firewall.get().arn());
			SubscriptionSummary plan = this.plan(resources).orElse(null);
			if ((plan != null) && FREE.equals(plan.planTier())) {
				this.endPlan(plan, resources);
			}
		}
	}

	private void endPlan(SubscriptionSummary plan, List<String> resources) throws Exception {
		this.progress.accept("Ending CloudFront's plan");
		if (plan.scheduledChange() == null) {
			this.retry("CloudFront's plan to be ended", () -> {
				SubscriptionSummary current = this.plan(resources).orElse(null);
				if ((current != null) && (current.scheduledChange() == null)) {
					this.plans.cancelSubscription((request) -> request.arn(current.arn()).ifMatch(current.eTag()));
				}
			}, ConflictException.class);
		}
		long end = System.currentTimeMillis() + this.timeout.toMillis();
		while (System.currentTimeMillis() < end) {
			SubscriptionSummary current = this.plan(resources).orElse(null);
			if (current == null) {
				return;
			}
			if (!FREE.equals(current.planTier())) {
				throw new IllegalStateException("CloudFront's " + current.planTier()
						+ " plan is paid to the end of the month, so ends then. Try again once it has");
			}
			Thread.sleep(this.pollInterval.toMillis());
		}
		throw new IllegalStateException("CloudFront's plan did not end in time");
	}

	/*
	 * ============================ Removing =============================
	 */

	/**
	 * Finds the application's parts, in the order removed. The plan is removed
	 * before the distribution, and the rest after.
	 *
	 * @param application Name of the application.
	 * @return Parts.
	 */
	List<TakeDown.Part> find(String application) {
		List<TakeDown.Part> parts = new ArrayList<>();
		Optional<WebACLSummary> firewall = this.firewall(firewallName(application));
		if (firewall.isPresent()) {
			this.plan(List.of(firewall.get().arn()))
					.ifPresent((plan) -> parts.add(new TakeDown.Part(PLAN, plan.arn(), REGION.id())));
			parts.add(new TakeDown.Part(FIREWALL, firewall.get().name(), REGION.id()));
		}
		parts.addAll(this.findCertificates(application));
		return parts;
	}

	private List<TakeDown.Part> findCertificates(String application) {
		List<TakeDown.Part> parts = new ArrayList<>();
		this.acm.listCertificatesPaginator((request) -> {
		}).certificateSummaryList().forEach((summary) -> {
			boolean isOwn = this.acm
					.listTagsForCertificate((request) -> request.certificateArn(summary.certificateArn())).tags().stream()
					.anyMatch((tag) -> APPLICATION_TAG.equals(tag.key()) && application.equals(tag.value()));
			if (isOwn) {
				parts.add(new TakeDown.Part(CERTIFICATE, summary.certificateArn(), REGION.id()));
			}
		});
		return parts;
	}

	/**
	 * Removes a part.
	 *
	 * @param part From {@link #find(String)}.
	 * @throws Exception If fails.
	 */
	void remove(TakeDown.Part part) throws Exception {
		switch (part.kind()) {
		case PLAN -> {
			SubscriptionSummary plan = this.planByArn(part.name()).orElse(null);
			if (plan != null) {
				this.endPlan(plan, plan.resourceArns());
			}
		}
		case FIREWALL -> {
			this.progress.accept("Removing the firewall " + part.name());
			this.retry("the firewall " + part.name() + " to be free", () -> {
				WebACLSummary firewall = this.firewall(part.name()).orElse(null);
				if (firewall != null) {
					try {
						this.waf.deleteWebACL((request) -> request.name(firewall.name()).scope(Scope.CLOUDFRONT)
								.id(firewall.id()).lockToken(firewall.lockToken()));
					} catch (WafNonexistentItemException ex) {
						// Already removed
					}
				}
			}, WafAssociatedItemException.class, WafOptimisticLockException.class, WafUnavailableEntityException.class);
		}
		case CERTIFICATE -> {
			this.progress.accept("Removing the certificate " + part.name());
			this.retry("the certificate to be free", () -> {
				try {
					this.acm.deleteCertificate((request) -> request.certificateArn(part.name()));
				} catch (software.amazon.awssdk.services.acm.model.ResourceNotFoundException ex) {
					// Already removed
				}
			}, ResourceInUseException.class);
		}
		default -> throw new IllegalStateException("Unknown part " + part.kind());
		}
	}

	private Optional<SubscriptionSummary> planByArn(String arn) {
		String token = null;
		do {
			String next = token;
			var page = this.plans.listSubscriptions((request) -> request.nextToken(next));
			for (SubscriptionSummary plan : page.subscriptionSummaries()) {
				if (arn.equals(plan.arn())) {
					return Optional.of(plan);
				}
			}
			token = page.nextToken();
		} while (token != null);
		return Optional.empty();
	}

	/**
	 * Obtains the name of the application's firewall, as its stack would name it.
	 */
	private static String firewallName(String application) {
		return Deployer.stackName(application, FrontDoor.EDGE_FIRST_STACK);
	}

	@FunctionalInterface
	private static interface Attempt {
		void run() throws Exception;
	}

	/**
	 * Tries again while AWS answers it is not ready.
	 */
	@SafeVarargs
	private void retry(String waitingFor, Attempt attempt, Class<? extends AwsServiceException>... notReady)
			throws Exception {
		long end = System.currentTimeMillis() + this.timeout.toMillis();
		while (true) {
			try {
				attempt.run();
				return;
			} catch (AwsServiceException ex) {
				boolean isNotReady = List.of(notReady).stream().anyMatch((type) -> type.isInstance(ex));
				if (!isNotReady) {
					throw ex;
				} else if (System.currentTimeMillis() >= end) {
					throw new IllegalStateException("Waited too long for " + waitingFor + ": " + ex.getMessage(), ex);
				}
			}
			Thread.sleep(this.pollInterval.toMillis());
		}
	}

	/*
	 * ============================ Template =============================
	 */

	/**
	 * Values the template's functions give.
	 */
	private class Values {

		private final String stackName;

		private final Map<String, String> inputs;

		/**
		 * ARN of each resource made, by logical id.
		 */
		private final Map<String, String> made = new LinkedHashMap<>();

		private Values(String stackName, Map<String, String> inputs) {
			this.stackName = stackName;
			this.inputs = inputs;
		}

		/**
		 * Resolves the functions OfficeCloud uses in these templates. Any other
		 * fails, rather than being sent to AWS as it is.
		 */
		@SuppressWarnings("unchecked")
		private Object resolve(Object value) {
			if (value instanceof List<?> list) {
				List<Object> resolved = new ArrayList<>();
				list.forEach((item) -> resolved.add(this.resolve(item)));
				return resolved;
			} else if (value instanceof Map<?, ?> map) {
				if (map.size() == 1) {
					String key = String.valueOf(map.keySet().iterator().next());
					Object argument = map.values().iterator().next();
					if ("Ref".equals(key)) {
						return this.variable((String) argument);
					} else if ("Fn::GetAtt".equals(key)) {
						List<String> attribute = (List<String>) argument;
						return this.variable(attribute.get(0) + "." + attribute.get(1));
					} else if ("Fn::Sub".equals(key) && (argument instanceof String text)) {
						return VARIABLE.matcher(text)
								.replaceAll((match) -> Matcher.quoteReplacement(this.variable(match.group(1))));
					} else if (key.startsWith("Fn::")) {
						throw new IllegalStateException(key + " of " + this.stackName + " needs a stack");
					}
				}
				Map<String, Object> resolved = new LinkedHashMap<>();
				map.forEach((key, item) -> resolved.put(String.valueOf(key), this.resolve(item)));
				return resolved;
			}
			return value;
		}

		private String variable(String name) {
			switch (name) {
			case "AWS::StackName":
				return this.stackName;
			case "AWS::Region":
				return REGION.id();
			case "AWS::Partition":
				return "aws";
			case "AWS::AccountId":
				return EdgeParts.this.account.get();
			default:
				String value = this.inputs.get(name);
				if (value == null) {
					value = this.made.get(name.endsWith(".Arn") ? name.substring(0, name.length() - 4) : name);
				}
				if (value == null) {
					throw new IllegalStateException("Nothing gives " + name + " of " + this.stackName);
				}
				return value;
			}
		}

		/**
		 * Indicates whether an output is of a resource left out.
		 */
		@SuppressWarnings("unchecked")
		private boolean isLeftOut(Object value, Map<String, Object> template) {
			if (!(value instanceof Map<?, ?> map) || !(map.get("Ref") instanceof String id)) {
				return false;
			}
			Object resource = ((Map<String, Object>) template.getOrDefault("Resources", Map.of())).get(id);
			return (resource instanceof Map<?, ?> found) && LEFT_OUT.contains(found.get("Type"));
		}
	}

	/**
	 * Gives a request the properties of a template, as both name them the same. A
	 * property the request does not have fails, rather than being lost.
	 *
	 * @param builder    Builder of the request, or of part of it.
	 * @param properties Properties, with every value resolved.
	 */
	static void populate(SdkPojo builder, Map<String, Object> properties) {
		Map<String, SdkField<?>> fields = new LinkedHashMap<>();
		builder.sdkFields().forEach((field) -> fields.put(field.locationName(), field));
		properties.forEach((name, value) -> {
			SdkField<?> field = fields.get(name);
			if (field == null) {
				throw new IllegalStateException(
						"AWS takes no " + name + " in " + builder.getClass().getEnclosingClass().getSimpleName());
			}
			field.set(builder, convert(field, value));
		});
	}

	@SuppressWarnings("unchecked")
	private static Object convert(SdkField<?> field, Object value) {
		MarshallingType<?> type = field.marshallingType();
		if (type == MarshallingType.SDK_POJO) {
			SdkPojo builder = field.constructor().get();
			populate(builder, (Map<String, Object>) value);
			return ((SdkBuilder<?, ?>) builder).build();
		} else if (type == MarshallingType.LIST) {
			SdkField<?> member = field.getTrait(ListTrait.class).memberFieldInfo();
			List<Object> list = new ArrayList<>();
			((List<Object>) value).forEach((item) -> list.add(convert(member, item)));
			return list;
		} else if (type == MarshallingType.SDK_BYTES) {
			return SdkBytes.fromUtf8String((String) value);
		} else if (type == MarshallingType.LONG) {
			return ((Number) value).longValue();
		} else if (type == MarshallingType.INTEGER) {
			return ((Number) value).intValue();
		} else if ((type == MarshallingType.STRING) || (type == MarshallingType.BOOLEAN)) {
			return value;
		}
		throw new IllegalStateException("Can not give AWS " + field.locationName() + " of type " + type);
	}

}
