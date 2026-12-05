package net.officefloor.build.maven.run;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.GetQueryResultsResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.QueryStatus;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResultField;

/**
 * <p>
 * Asks what was done in the application, with a Logs Insights query of its log
 * group, as the AI does locally and once live.
 * <p>
 * Usage lines have the field <code>usage</code>, so a query of usage starts
 * with <code>filter ispresent(usage)</code>. Each line kept while prototyping
 * also names its <code>change</code> and <code>prompt</code>.
 *
 * @author Daniel Sagenschneider
 */
public class UsageQuery {

	/**
	 * Longest a query may take.
	 */
	private static final Duration QUERY_TIMEOUT = Duration.ofMinutes(2);

	/**
	 * Most rows given back.
	 */
	public static final int MOST_ROWS = 1000;

	/**
	 * Runs a query.
	 *
	 * @param logs     {@link CloudWatchLogsClient}.
	 * @param logGroup Log group.
	 * @param query    Logs Insights query.
	 * @param since    How far back to look.
	 * @param clock    {@link Clock}.
	 * @return Each row, its fields by name.
	 * @throws Exception If the query fails, with why.
	 */
	public static List<Map<String, String>> run(CloudWatchLogsClient logs, String logGroup, String query,
			Duration since, Clock clock) throws Exception {
		Instant now = Instant.now(clock);
		String id = logs.startQuery((request) -> request.logGroupName(logGroup)
				.startTime(now.minus(since).getEpochSecond()).endTime(now.plusSeconds(60).getEpochSecond())
				.queryString(query).limit(MOST_ROWS)).queryId();
		long end = System.currentTimeMillis() + QUERY_TIMEOUT.toMillis();
		while (System.currentTimeMillis() < end) {
			GetQueryResultsResponse response = logs.getQueryResults((request) -> request.queryId(id));
			QueryStatus status = response.status();
			if (status == QueryStatus.COMPLETE) {
				List<Map<String, String>> rows = new ArrayList<>();
				for (List<ResultField> fields : response.results()) {
					Map<String, String> row = new LinkedHashMap<>();
					for (ResultField field : fields) {
						if (!"@ptr".equals(field.field())) {
							row.put(field.field(), field.value());
						}
					}
					rows.add(row);
				}
				return rows;
			} else if ((status == QueryStatus.FAILED) || (status == QueryStatus.CANCELLED)
					|| (status == QueryStatus.TIMEOUT)) {
				throw new IllegalStateException("The query " + status.toString().toLowerCase(java.util.Locale.ROOT));
			}
			Thread.sleep(200);
		}
		throw new IllegalStateException("The query took longer than " + QUERY_TIMEOUT.toSeconds() + " seconds");
	}

}
