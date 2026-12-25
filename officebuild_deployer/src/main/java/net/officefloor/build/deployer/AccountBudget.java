package net.officefloor.build.deployer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.budgets.BudgetsClient;
import software.amazon.awssdk.services.budgets.model.Budget;
import software.amazon.awssdk.services.budgets.model.BudgetType;
import software.amazon.awssdk.services.budgets.model.BudgetedAndActualAmounts;
import software.amazon.awssdk.services.budgets.model.CalculatedSpend;
import software.amazon.awssdk.services.budgets.model.ComparisonOperator;
import software.amazon.awssdk.services.budgets.model.Notification;
import software.amazon.awssdk.services.budgets.model.NotificationType;
import software.amazon.awssdk.services.budgets.model.NotificationWithSubscribers;
import software.amazon.awssdk.services.budgets.model.Spend;
import software.amazon.awssdk.services.budgets.model.Subscriber;
import software.amazon.awssdk.services.budgets.model.SubscriptionType;
import software.amazon.awssdk.services.budgets.model.ThresholdType;
import software.amazon.awssdk.services.budgets.model.TimeUnit;
import software.amazon.awssdk.services.costexplorer.CostExplorerClient;
import software.amazon.awssdk.services.costexplorer.model.AnomalyMonitor;
import software.amazon.awssdk.services.costexplorer.model.AnomalySubscriptionFrequency;
import software.amazon.awssdk.services.costexplorer.model.Dimension;
import software.amazon.awssdk.services.costexplorer.model.MatchOption;
import software.amazon.awssdk.services.costexplorer.model.MonitorDimension;
import software.amazon.awssdk.services.costexplorer.model.MonitorType;
import software.amazon.awssdk.services.costexplorer.model.SubscriberType;
import software.amazon.awssdk.services.freetier.FreeTierClient;
import software.amazon.awssdk.services.freetier.model.FreeTierUsage;
import software.amazon.awssdk.services.freetier.model.GetAccountPlanStateResponse;

/**
 * <p>
 * The account's running budget, an AWS Budget of the name {@link #NAME}, with
 * AWS's own emails as it is spent, and as spending jumps unusually. A Budget the
 * person made of any other name is left alone. Without actions it costs
 * nothing, to have or to read.
 * <p>
 * Every figure is AWS's own, with none worked out here.
 *
 * @author Daniel Sagenschneider
 */
public final class AccountBudget {

	/**
	 * Name of the Budget, and of the watch for unusual spending.
	 */
	public static final String NAME = "OfficeAssistant";

	/**
	 * Status of the costs read, with the Budget's figures.
	 */
	public static final String READ = "read";

	/**
	 * Status of the account without the Budget, so nothing says what is spent.
	 */
	public static final String NO_BUDGET = "no_budget";

	/**
	 * Status of the Budget set.
	 */
	public static final String SET = "set";

	/**
	 * Status of an amount that is not one, or is more than {@link #MOST}.
	 */
	public static final String NOT_AN_AMOUNT = "not_an_amount";

	/**
	 * Status of an email address needed to make the Budget, or that is not one.
	 */
	public static final String NOT_AN_EMAIL = "not_an_email";

	/**
	 * Status of the Budget AWS refused to set.
	 */
	public static final String FAILED = "failed";

	/**
	 * Most the Budget may be, in dollars a month, to catch a slip in typing.
	 */
	public static final BigDecimal MOST = new BigDecimal(1_000_000);

	/**
	 * Part of a free allowance used, in percent, from which it is near its
	 * limit, as AWS's own alerts are.
	 */
	static final int NEAR_PERCENT = 85;

	/**
	 * Least AWS thinks was spent unusually, in dollars, to email of it.
	 */
	static final String UNUSUAL = "1";

	/**
	 * Months before this one the Budget starts, so its history is seen from the
	 * first day.
	 */
	private static final int MONTHS_BEFORE = 11;

	private static final String DOLLARS = "USD";

	private static final Region REGION = Region.US_EAST_1;

	/**
	 * Reads the costs. What AWS will not say of the free allowances, or the
	 * credits, is left out.
	 *
	 * @param access  {@link AwsAccess}.
	 * @param account Account.
	 * @param now     Time read.
	 * @return Costs, with <code>status</code> {@link #READ} or
	 *         {@link #NO_BUDGET}.
	 */
	public static Map<String, Object> read(AwsAccess access, String account, Instant now) {
		Map<String, Object> costs = new LinkedHashMap<>();
		LocalDate month = LocalDate.ofInstant(now, ZoneOffset.UTC).withDayOfMonth(1);
		try (BudgetsClient budgets = access.configure(BudgetsClient.builder(), REGION).build()) {
			Budget budget = find(budgets, account);
			costs.put("status", (budget == null) ? NO_BUDGET : READ);
			costs.put("account", account);
			costs.put("month", month.toString());
			if (budget != null) {
				costs.put("budget", isZero(notifications(budgets, account)) ? "0" : amount(budget.budgetLimit()));
				CalculatedSpend spend = budget.calculatedSpend();
				put(costs, "spent", (spend == null) ? null : amount(spend.actualSpend()));
				put(costs, "forecast", (spend == null) ? null : amount(spend.forecastedSpend()));
				costs.put("months", months(budgets, account, month));
			}
		}
		try (FreeTierClient freeTier = access.configure(FreeTierClient.builder(), REGION).build()) {
			try {
				GetAccountPlanStateResponse plan = freeTier.getAccountPlanState((request) -> {
				});
				put(costs, "plan", plan.accountPlanTypeAsString());
				if ((plan.accountPlanRemainingCredits() != null)
						&& (plan.accountPlanRemainingCredits().amount() != null)
						&& (plan.accountPlanRemainingCredits().amount() > 0)) {
					costs.put("credits", money(BigDecimal.valueOf(plan.accountPlanRemainingCredits().amount())));
				}
			} catch (RuntimeException ex) {
				// No plan known, as of an account of an organisation
			}
			try {
				List<Map<String, Object>> allowances = new ArrayList<>();
				freeTier.getFreeTierUsagePaginator((request) -> {
				}).freeTierUsages().forEach((usage) -> {
					Map<String, Object> allowance = allowance(usage);
					if (allowance != null) {
						allowances.add(allowance);
					}
				});
				costs.put("allowances", allowances);
			} catch (RuntimeException ex) {
				// AWS says nothing of its allowances
			}
		}
		costs.put("read", now.toString());
		return costs;
	}

	/**
	 * Sets the Budget, making it if there is none, then the watch for unusual
	 * spending. Changing only its amount keeps where it emails.
	 *
	 * @param access  {@link AwsAccess}.
	 * @param account Account.
	 * @param given   Dollars a month. <code>0</code> emails at the first cent.
	 * @param email   Where AWS emails, or <code>null</code> to keep it.
	 * @param now     Time.
	 * @return <code>status</code>: {@link #SET}, {@link #NOT_AN_AMOUNT},
	 *         {@link #NOT_AN_EMAIL} or {@link #FAILED}. When {@link #SET},
	 *         <code>unusual</code> says whether AWS watches for unusual spending.
	 */
	public static Map<String, Object> set(AwsAccess access, String account, String given, String email, Instant now) {
		BigDecimal amount = amountOf(given);
		if (amount == null) {
			return Map.of("status", NOT_AN_AMOUNT);
		}
		String to = ((email == null) || email.isBlank()) ? null : email.strip();
		if ((to != null) && !isEmail(to)) {
			return Map.of("status", NOT_AN_EMAIL);
		}
		try (BudgetsClient budgets = access.configure(BudgetsClient.builder(), REGION).build()) {
			Budget existing = find(budgets, account);
			List<Notification> had = (existing == null) ? List.of() : notifications(budgets, account);
			Set<String> addresses = new LinkedHashSet<>();
			if (to != null) {
				addresses.add(to);
			} else {
				for (Notification notification : had) {
					subscribers(budgets, account, notification).forEach((subscriber) -> addresses.add(subscriber.address()));
				}
			}
			if (addresses.isEmpty()) {
				return Map.of("status", NOT_AN_EMAIL);
			}
			List<Subscriber> subscribers = addresses.stream().map((address) -> Subscriber.builder()
					.subscriptionType(SubscriptionType.EMAIL).address(address).build()).toList();
			List<Notification> wanted = wanted(amount);
			Spend limit = Spend.builder().unit(DOLLARS)
					.amount((amount.signum() == 0) ? BigDecimal.ONE : amount).build();
			if (existing == null) {
				Instant start = LocalDate.ofInstant(now, ZoneOffset.UTC).withDayOfMonth(1).minusMonths(MONTHS_BEFORE)
						.atStartOfDay(ZoneOffset.UTC).toInstant();
				budgets.createBudget((request) -> request.accountId(account)
						.budget((budget) -> budget.budgetName(NAME).budgetType(BudgetType.COST)
								.timeUnit(TimeUnit.MONTHLY).budgetLimit(limit)
								.timePeriod((period) -> period.start(start)))
						.notificationsWithSubscribers(wanted.stream().map((notification) -> NotificationWithSubscribers
								.builder().notification(notification).subscribers(subscribers).build()).toList()));
			} else {
				budgets.updateBudget((request) -> request.accountId(account).newBudget(
						existing.toBuilder().budgetLimit(limit).calculatedSpend((CalculatedSpend) null).build()));

				// The emails wanted made before any other goes, so it always emails
				for (Notification notification : wanted) {
					Notification same = had.stream().filter((has) -> isSame(has, notification)).findFirst().orElse(null);
					if (same == null) {
						budgets.createNotification((request) -> request.accountId(account).budgetName(NAME)
								.notification(notification).subscribers(subscribers));
					} else if (to != null) {
						readdress(budgets, account, same, subscribers);
					}
				}
				for (Notification notification : had) {
					if (wanted.stream().noneMatch((want) -> isSame(notification, want))) {
						budgets.deleteNotification((request) -> request.accountId(account).budgetName(NAME)
								.notification(notification));
					}
				}
			}
			Map<String, Object> answer = new LinkedHashMap<>();
			answer.put("status", SET);
			answer.put("unusual", watch(access, addresses, to != null));
			return answer;
		} catch (RuntimeException ex) {
			return Map.of("status", FAILED, "message", String.valueOf(ex.getMessage()));
		}
	}

	/**
	 * Has AWS email of unusual spending. AWS allows an account one monitor of its
	 * services, so one already there is used.
	 *
	 * @return Whether AWS watches. The Budget is set whether it does or not.
	 */
	private static boolean watch(AwsAccess access, Set<String> addresses, boolean isReaddressed) {
		try (CostExplorerClient costs = access.configure(CostExplorerClient.builder(), REGION).build()) {
			List<software.amazon.awssdk.services.costexplorer.model.Subscriber> subscribers = addresses.stream()
					.map((address) -> software.amazon.awssdk.services.costexplorer.model.Subscriber.builder()
							.type(SubscriberType.EMAIL).address(address).build())
					.toList();
			String token = null;
			do {
				String page = token;
				var found = costs.getAnomalySubscriptions((request) -> request.nextPageToken(page));
				for (var subscription : found.anomalySubscriptions()) {
					if (NAME.equals(subscription.subscriptionName())) {
						if (isReaddressed) {
							costs.updateAnomalySubscription((request) -> request
									.subscriptionArn(subscription.subscriptionArn()).subscribers(subscribers));
						}
						return true;
					}
				}
				token = found.nextPageToken();
			} while ((token != null) && !token.isBlank());

			String monitor = monitor(costs);
			costs.createAnomalySubscription((request) -> request.anomalySubscription((subscription) -> subscription
					.subscriptionName(NAME).monitorArnList(monitor).subscribers(subscribers)
					.frequency(AnomalySubscriptionFrequency.DAILY)
					.thresholdExpression((expression) -> expression
							.dimensions((dimension) -> dimension.key(Dimension.ANOMALY_TOTAL_IMPACT_ABSOLUTE)
									.matchOptions(MatchOption.GREATER_THAN_OR_EQUAL).values(UNUSUAL)))));
			return true;
		} catch (RuntimeException ex) {
			return false;
		}
	}

	/**
	 * Obtains the monitor of the account's services, making it if there is none.
	 */
	private static String monitor(CostExplorerClient costs) {
		String token = null;
		do {
			String page = token;
			var found = costs.getAnomalyMonitors((request) -> request.nextPageToken(page));
			for (AnomalyMonitor monitor : found.anomalyMonitors()) {
				if ((monitor.monitorType() == MonitorType.DIMENSIONAL)
						&& (monitor.monitorDimension() == MonitorDimension.SERVICE)) {
					return monitor.monitorArn();
				}
			}
			token = found.nextPageToken();
		} while ((token != null) && !token.isBlank());
		return costs.createAnomalyMonitor((request) -> request.anomalyMonitor((monitor) -> monitor.monitorName(NAME)
				.monitorType(MonitorType.DIMENSIONAL).monitorDimension(MonitorDimension.SERVICE))).monitorArn();
	}

	/**
	 * Emails the Budget sends. Of $0, at the first cent, else at 80% spent, and
	 * once AWS forecasts the month will pass it.
	 */
	private static List<Notification> wanted(BigDecimal amount) {
		if (amount.signum() == 0) {
			return List.of(notification(NotificationType.ACTUAL, 0.01, ThresholdType.ABSOLUTE_VALUE));
		}
		return List.of(notification(NotificationType.ACTUAL, 80, ThresholdType.PERCENTAGE),
				notification(NotificationType.FORECASTED, 100, ThresholdType.PERCENTAGE));
	}

	private static Notification notification(NotificationType type, double threshold, ThresholdType thresholdType) {
		return Notification.builder().notificationType(type).threshold(threshold).thresholdType(thresholdType)
				.comparisonOperator(ComparisonOperator.GREATER_THAN).build();
	}

	/**
	 * Indicates whether two are the same email, whatever its state. AWS leaves
	 * the threshold's type out when a percentage.
	 */
	private static boolean isSame(Notification one, Notification two) {
		return (one.notificationType() == two.notificationType()) && one.threshold().equals(two.threshold())
				&& (isAbsolute(one) == isAbsolute(two)) && (one.comparisonOperator() == two.comparisonOperator());
	}

	private static boolean isAbsolute(Notification notification) {
		return notification.thresholdType() == ThresholdType.ABSOLUTE_VALUE;
	}

	/**
	 * A Budget of $0 is one of $1, as AWS's own zero spend budget, emailing at
	 * the first cent.
	 */
	private static boolean isZero(List<Notification> notifications) {
		Notification zero = wanted(BigDecimal.ZERO).get(0);
		return notifications.stream().anyMatch((notification) -> isSame(notification, zero));
	}

	private static void readdress(BudgetsClient budgets, String account, Notification notification,
			List<Subscriber> wanted) {
		List<Subscriber> had = subscribers(budgets, account, notification);
		for (Subscriber subscriber : wanted) {
			if (had.stream().noneMatch((has) -> subscriber.address().equals(has.address()))) {
				budgets.createSubscriber((request) -> request.accountId(account).budgetName(NAME)
						.notification(notification).subscriber(subscriber));
			}
		}
		for (Subscriber subscriber : had) {
			if (wanted.stream().noneMatch((want) -> want.address().equals(subscriber.address()))) {
				budgets.deleteSubscriber((request) -> request.accountId(account).budgetName(NAME)
						.notification(notification).subscriber(subscriber));
			}
		}
	}

	private static Budget find(BudgetsClient budgets, String account) {
		try {
			return budgets.describeBudget((request) -> request.accountId(account).budgetName(NAME)).budget();
		} catch (software.amazon.awssdk.services.budgets.model.NotFoundException ex) {
			return null;
		}
	}

	private static List<Notification> notifications(BudgetsClient budgets, String account) {
		return budgets.describeNotificationsForBudget((request) -> request.accountId(account).budgetName(NAME))
				.notifications();
	}

	private static List<Subscriber> subscribers(BudgetsClient budgets, String account, Notification notification) {
		return budgets.describeSubscribersForNotification(
				(request) -> request.accountId(account).budgetName(NAME).notification(notification)).subscribers()
				.stream().filter((subscriber) -> subscriber.subscriptionType() == SubscriptionType.EMAIL).toList();
	}

	/**
	 * What was spent in each month before this one, oldest first.
	 */
	private static List<Map<String, Object>> months(BudgetsClient budgets, String account, LocalDate month) {
		Map<String, String> spent = new java.util.TreeMap<>();
		try {
			budgets.describeBudgetPerformanceHistoryPaginator(
					(request) -> request.accountId(account).budgetName(NAME)).forEach((page) -> {
						if (page.budgetPerformanceHistory() == null) {
							return;
						}
						for (BudgetedAndActualAmounts amounts : page.budgetPerformanceHistory()
								.budgetedAndActualAmountsList()) {
							String amount = amount(amounts.actualAmount());
							if ((amount != null) && (amounts.timePeriod() != null)
									&& (amounts.timePeriod().start() != null)) {
								LocalDate start = LocalDate.ofInstant(amounts.timePeriod().start(), ZoneOffset.UTC);
								if (start.isBefore(month)) {
									spent.put(start.toString(), amount);
								}
							}
						}
					});
		} catch (software.amazon.awssdk.services.budgets.model.NotFoundException ex) {
			// None yet, as AWS works it out some hours after the Budget is made
		}
		List<Map<String, Object>> months = new ArrayList<>();
		spent.forEach((start, amount) -> {
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("month", start);
			entry.put("spent", amount);
			months.add(entry);
		});
		return months;
	}

	/**
	 * A free allowance in use, or <code>null</code> if AWS gives no limit.
	 */
	private static Map<String, Object> allowance(FreeTierUsage usage) {
		if ((usage.limit() == null) || (usage.limit() <= 0) || (usage.actualUsageAmount() == null)) {
			return null;
		}
		double most = Math.max(usage.actualUsageAmount(),
				(usage.forecastedUsageAmount() == null) ? 0 : usage.forecastedUsageAmount());
		if (most <= 0) {
			return null;
		}
		Map<String, Object> allowance = new LinkedHashMap<>();
		allowance.put("service", usage.service());
		put(allowance, "what", usage.description());
		put(allowance, "unit", usage.unit());
		allowance.put("used", usage.actualUsageAmount());
		put(allowance, "forecast", usage.forecastedUsageAmount());
		allowance.put("limit", usage.limit());
		allowance.put("near", (most * 100) >= (usage.limit() * NEAR_PERCENT));
		return allowance;
	}

	/**
	 * Obtains the amount given, in dollars and cents, or <code>null</code> if it
	 * is not one.
	 */
	private static BigDecimal amountOf(String given) {
		String text = (given == null) ? "" : given.strip();
		if (!text.matches("\\d{1,9}(\\.\\d{1,2})?")) {
			return null;
		}
		BigDecimal amount = new BigDecimal(text);
		return (amount.compareTo(MOST) > 0) ? null : amount;
	}

	private static boolean isEmail(String email) {
		return (email.length() <= 50) && email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
	}

	private static String amount(Spend spend) {
		return ((spend == null) || (spend.amount() == null)) ? null : money(spend.amount());
	}

	private static String money(BigDecimal amount) {
		BigDecimal cents = amount.setScale(2, RoundingMode.HALF_UP);
		return ((cents.stripTrailingZeros().scale() <= 0) ? cents.setScale(0) : cents).toPlainString();
	}

	private static void put(Map<String, Object> to, String key, Object value) {
		if (value != null) {
			to.put(key, value);
		}
	}

	/**
	 * All static.
	 */
	private AccountBudget() {
	}

}
