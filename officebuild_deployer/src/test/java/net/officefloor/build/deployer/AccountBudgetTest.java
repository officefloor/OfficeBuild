package net.officefloor.build.deployer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Tests the account's Budget, with a stand in answering as AWS does.
 *
 * @author Daniel Sagenschneider
 */
public class AccountBudgetTest {

	private static final String ACCOUNT = "123456789012";

	private static final String ADMINISTRATOR = "arn:aws:iam::123456789012:user/administrator";

	private static final Instant NOW = Instant.parse("2026-12-15T09:00:00Z");

	private static final ObjectMapper mapper = new ObjectMapper();

	private HttpServer server;

	private final List<String> asked = new ArrayList<>();

	/**
	 * What AWS refuses, by its operation.
	 */
	private final List<String> refused = new ArrayList<>();

	private ObjectNode budget = null;

	/**
	 * Emails of the Budget, each its notification and addresses.
	 */
	private final Map<JsonNode, List<String>> emails = new java.util.LinkedHashMap<>();

	private final ArrayNode monitors = mapper.createArrayNode();

	private final ArrayNode subscriptions = mapper.createArrayNode();

	private String history = "[]";

	private String plan = "{\"accountId\":\"123456789012\",\"accountPlanType\":\"PAID\",\"accountPlanStatus\":\"ACTIVE\"}";

	private String usages = "[]";

	@BeforeEach
	public void start() throws Exception {
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		this.server.createContext("/", (exchange) -> {
			String target = exchange.getRequestHeaders().getFirst("X-Amz-Target");
			String operation = target.substring(target.indexOf('.') + 1);
			JsonNode input = mapper.readTree(exchange.getRequestBody().readAllBytes());
			int status = 200;
			String answer;
			synchronized (this) {
				this.asked.add(operation);
				answer = this.refused.contains(operation) ? null : this.answer(operation, input);
			}
			if (answer == null) {
				status = 400;
				answer = this.refused.contains(operation) ? "{\"__type\":\"AccessDeniedException\"}"
						: "{\"__type\":\"NotFoundException\"}";
			}
			byte[] body = answer.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/x-amz-json-1.1");
			exchange.sendResponseHeaders(status, body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		this.server.start();
	}

	@AfterEach
	public void stop() {
		this.server.stop(0);
	}

	private static List<String> addresses(JsonNode subscribers) {
		List<String> addresses = new ArrayList<>();
		subscribers.forEach((subscriber) -> addresses.add(subscriber.path("Address").asString()));
		return addresses;
	}

	private static String listed(List<String> addresses) {
		return String.join(",", addresses.stream()
				.map((address) -> "{\"SubscriptionType\":\"EMAIL\",\"Address\":\"" + address + "\"}").toList());
	}

	private String answer(String operation, JsonNode input) {
		JsonNode notification = input.path("Notification");
		switch (operation) {
		case "DescribeBudget":
			return (this.budget == null) ? null : "{\"Budget\":" + this.budget + "}";
		case "CreateBudget":
			this.budget = (ObjectNode) input.path("Budget");
			input.path("NotificationsWithSubscribers").forEach((each) -> this.emails.put(each.path("Notification"),
					addresses(each.path("Subscribers"))));
			return "{}";
		case "UpdateBudget":
			this.budget = (ObjectNode) input.path("NewBudget");
			return "{}";
		case "DescribeNotificationsForBudget":
			return "{\"Notifications\":" + mapper.valueToTree(this.emails.keySet()) + "}";
		case "DescribeSubscribersForNotification":
			return "{\"Subscribers\":[" + listed(this.emails.get(notification)) + "]}";
		case "CreateNotification":
			this.emails.put(notification, addresses(input.path("Subscribers")));
			return "{}";
		case "DeleteNotification":
			this.emails.remove(notification);
			assertFalse(this.emails.isEmpty(), "Always emails");
			return "{}";
		case "CreateSubscriber":
			this.emails.get(notification).add(input.path("Subscriber").path("Address").asString());
			return "{}";
		case "DeleteSubscriber":
			this.emails.get(notification).remove(input.path("Subscriber").path("Address").asString());
			return "{}";
		case "DescribeBudgetPerformanceHistory":
			return "{\"BudgetPerformanceHistory\":{\"BudgetedAndActualAmountsList\":" + this.history + "}}";
		case "GetAnomalySubscriptions":
			return "{\"AnomalySubscriptions\":" + this.subscriptions + "}";
		case "CreateAnomalySubscription":
			this.subscriptions
					.add(((ObjectNode) input.path("AnomalySubscription")).put("SubscriptionArn", "arn:subscription"));
			return "{\"SubscriptionArn\":\"arn:subscription\"}";
		case "UpdateAnomalySubscription":
			((ObjectNode) this.subscriptions.get(0)).set("Subscribers", input.path("Subscribers"));
			return "{\"SubscriptionArn\":\"arn:subscription\"}";
		case "GetAnomalyMonitors":
			return "{\"AnomalyMonitors\":" + this.monitors + "}";
		case "CreateAnomalyMonitor":
			this.monitors.add(((ObjectNode) input.path("AnomalyMonitor")).put("MonitorArn", "arn:made"));
			return "{\"MonitorArn\":\"arn:made\"}";
		case "GetAccountPlanState":
			return this.plan;
		case "GetFreeTierUsage":
			return "{\"freeTierUsages\":" + this.usages + "}";
		default:
			throw new IllegalStateException("Not expected: " + operation);
		}
	}

	private final AwsAccess access = new AwsAccess() {

		@Override
		public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C> B configure(B builder, Region region) {
			return builder.region(region).credentialsProvider(this.getCredentials())
					.httpClientBuilder(UrlConnectionHttpClient.builder()).endpointOverride(this.getEndpoint().get());
		}

		@Override
		public Optional<URI> getEndpoint() {
			return Optional.of(URI.create("http://127.0.0.1:" + AccountBudgetTest.this.server.getAddress().getPort()));
		}

		@Override
		public AwsCredentialsProvider getCredentials() {
			return StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));
		}
	};

	private Map<String, Object> set(String amount, String email) {
		return AccountBudget.set(this.access, ACCOUNT, amount, email, NOW);
	}

	private Map<String, Object> read() {
		return Costs.read(this.access, ADMINISTRATOR, NOW);
	}

	/**
	 * Each email, as its type, threshold and addresses.
	 */
	private List<String> emails() {
		return this.emails.entrySet().stream()
				.map((email) -> email.getKey().path("NotificationType").asString() + " "
						+ email.getKey().path("Threshold").asDouble() + " " + email.getValue())
				.toList();
	}

	@Test
	public void noBudget() {
		assertEquals(Map.of("status", "no_budget", "account", ACCOUNT, "month", "2026-12-01", "plan", "PAID",
				"allowances", List.of(), "read", "2026-12-15T09:00:00Z"), this.read());
	}

	@Test
	public void made() {
		assertEquals(Map.of("status", "set", "unusual", true), this.set("10", " person@shop.com "));
		assertEquals("OfficeAssistant", this.budget.path("BudgetName").asString());
		assertEquals("COST", this.budget.path("BudgetType").asString());
		assertEquals("MONTHLY", this.budget.path("TimeUnit").asString());
		assertEquals("10", this.budget.path("BudgetLimit").path("Amount").asString());
		assertEquals(Instant.parse("2026-01-01T00:00:00Z").getEpochSecond(),
				this.budget.path("TimePeriod").path("Start").asLong(), "History from the first day");
		assertEquals(List.of("ACTUAL 80.0 [person@shop.com]", "FORECASTED 100.0 [person@shop.com]"), this.emails());
		assertEquals("SERVICE", this.monitors.get(0).path("MonitorDimension").asString());
		JsonNode unusual = this.subscriptions.get(0);
		assertEquals("DAILY", unusual.path("Frequency").asString());
		assertEquals("arn:made", unusual.path("MonitorArnList").get(0).asString());
		assertEquals("ANOMALY_TOTAL_IMPACT_ABSOLUTE",
				unusual.path("ThresholdExpression").path("Dimensions").path("Key").asString());

		// AWS has worked nothing out yet
		Map<String, Object> read = this.read();
		assertEquals("read", read.get("status"));
		assertEquals("10", read.get("budget"));
		assertFalse(read.containsKey("spent"), read.toString());
	}

	@Test
	public void amountChangedKeepsTheEmail() {
		this.set("10", "person@shop.com");
		assertEquals("set", this.set("25.50", null).get("status"));
		assertEquals("25.50", this.read().get("budget"));
		assertEquals(List.of("ACTUAL 80.0 [person@shop.com]", "FORECASTED 100.0 [person@shop.com]"), this.emails());
		assertEquals(1, this.subscriptions.size(), "Watched once");
		assertEquals(1, this.monitors.size());
	}

	@Test
	public void toNothingAndBack() {
		this.set("10", "person@shop.com");
		this.set("0", null);
		assertEquals(List.of("ACTUAL 0.01 [person@shop.com]"), this.emails(), "At the first cent");
		assertEquals("0", this.read().get("budget"));
		this.set("1", null);
		assertEquals(List.of("ACTUAL 80.0 [person@shop.com]", "FORECASTED 100.0 [person@shop.com]"), this.emails());
		assertEquals("1", this.read().get("budget"), "Not taken as nothing");
	}

	@Test
	public void emailChanged() {
		this.set("10", "person@shop.com");
		this.set("10", "other@shop.com");
		assertEquals(List.of("ACTUAL 80.0 [other@shop.com]", "FORECASTED 100.0 [other@shop.com]"), this.emails());
		assertEquals(List.of("other@shop.com"), addresses(this.subscriptions.get(0).path("Subscribers")));
	}

	@Test
	public void theOneMonitorAllowedUsed() {
		this.monitors.add(mapper.createObjectNode().put("MonitorArn", "arn:theirs").put("MonitorName", "Theirs")
				.put("MonitorType", "DIMENSIONAL").put("MonitorDimension", "SERVICE"));
		this.set("10", "person@shop.com");
		assertFalse(this.asked.contains("CreateAnomalyMonitor"));
		assertEquals("arn:theirs", this.subscriptions.get(0).path("MonitorArnList").get(0).asString());
	}

	@Test
	public void setWithoutTheWatchWhenRefused() {
		this.refused.add("GetAnomalySubscriptions");
		assertEquals(Map.of("status", "set", "unusual", false), this.set("10", "person@shop.com"));
	}

	@Test
	public void refused() {
		for (String amount : new String[] { null, "", "ten", "-1", "1.234", "1000001", "$10" }) {
			assertEquals(Map.of("status", "not_an_amount"), this.set(amount, "person@shop.com"), amount);
		}
		assertEquals(Map.of("status", "not_an_email"), this.set("10", "person"));
		assertTrue(this.asked.isEmpty(), "AWS not asked");
		assertEquals(Map.of("status", "not_an_email"), this.set("10", null), "Needed to make it");
		this.refused.add("CreateBudget");
		assertEquals("failed", this.set("10", "person@shop.com").get("status"));
	}

	@Test
	public void figuresRead() {
		this.set("10", "person@shop.com");
		this.budget.set("CalculatedSpend",
				mapper.readTree("{\"ActualSpend\":{\"Amount\":\"3.216\",\"Unit\":\"USD\"},"
						+ "\"ForecastedSpend\":{\"Amount\":\"7.0\",\"Unit\":\"USD\"}}"));
		this.history = "[" + month("2026-12-01", "3.2") + "," + month("2026-11-01", "4") + ","
				+ month("2026-10-01", "2.5") + "]";
		this.plan = "{\"accountPlanType\":\"PAID\",\"accountPlanRemainingCredits\":{\"amount\":80.5,\"unit\":\"USD\"}}";
		this.usages = "[" + usage("Lambda", 500000, 860000, 1000000) + "," + usage("DynamoDB", 1, 2, 25) + ","
				+ usage("Unused", 0, 0, 25) + "]";
		Map<String, Object> read = this.read();
		assertEquals("3.22", read.get("spent"));
		assertEquals("7", read.get("forecast"));
		assertEquals("80.50", read.get("credits"));
		assertEquals(List.of(Map.of("month", "2026-10-01", "spent", "2.50"), Map.of("month", "2026-11-01", "spent", "4")),
				read.get("months"), "Before this month, oldest first");
		List<?> allowances = (List<?>) read.get("allowances");
		assertEquals(2, allowances.size(), "Only those in use");
		assertEquals(true, ((Map<?, ?>) allowances.get(0)).get("near"));
		assertEquals(false, ((Map<?, ?>) allowances.get(1)).get("near"));
	}

	@Test
	public void readWithoutTheFreeTier() {
		this.set("10", "person@shop.com");
		this.refused.addAll(List.of("GetAccountPlanState", "GetFreeTierUsage"));
		Map<String, Object> read = this.read();
		assertEquals("read", read.get("status"));
		assertFalse(read.containsKey("allowances"));
	}

	private static String month(String start, String amount) {
		return "{\"ActualAmount\":{\"Amount\":\"" + amount + "\",\"Unit\":\"USD\"},\"TimePeriod\":{\"Start\":"
				+ Instant.parse(start + "T00:00:00Z").getEpochSecond() + "}}";
	}

	private static String usage(String service, int used, int forecast, int limit) {
		return "{\"service\":\"" + service + "\",\"description\":\"Requests\",\"actualUsageAmount\":" + used
				+ ",\"forecastedUsageAmount\":" + forecast + ",\"limit\":" + limit + ",\"unit\":\"Requests\"}";
	}

}
