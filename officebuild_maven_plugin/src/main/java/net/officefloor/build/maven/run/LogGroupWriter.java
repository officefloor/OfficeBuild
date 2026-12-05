package net.officefloor.build.maven.run;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;

/**
 * <p>
 * Writes the lines the function writes to its log group in AWS Emulator, as
 * Lambda sends them to CloudWatch Logs, so Logs Insights queries are the same
 * locally and live.
 * <p>
 * Lines are sent in batches, in the background, so the function never waits
 * on them.
 *
 * @author Daniel Sagenschneider
 */
public class LogGroupWriter implements AutoCloseable {

	/**
	 * Most events in one call, below CloudWatch Logs' limit of 10,000.
	 */
	private static final int MOST_EVENTS = 1000;

	/**
	 * Most bytes in one call, below CloudWatch Logs' limit of 1 MB, with each
	 * event's own 26 bytes.
	 */
	private static final int MOST_BYTES = 800 * 1024;

	/**
	 * How often lines are sent.
	 */
	private static final long INTERVAL_MILLIS = 500;

	/**
	 * Names a stream as Lambda does, by the day it starts.
	 */
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC);

	private final CloudWatchLogsClient logs;

	private final String logGroup;

	private final String stream;

	private final Clock clock;

	private final Consumer<String> problems;

	private final LinkedBlockingQueue<InputLogEvent> queue = new LinkedBlockingQueue<>();

	private final Thread sender;

	private volatile boolean isOpen = true;

	/**
	 * Instantiate, creating the stream.
	 *
	 * @param logs     {@link CloudWatchLogsClient}.
	 * @param logGroup Log group, made by the application's stack.
	 * @param clock    {@link Clock} giving each line its time.
	 * @param problems Receives problems sending, which never stop the
	 *                 application.
	 */
	public LogGroupWriter(CloudWatchLogsClient logs, String logGroup, Clock clock, Consumer<String> problems) {
		this.logs = logs;
		this.logGroup = logGroup;
		this.clock = clock;
		this.problems = problems;
		this.stream = DAY.format(clock.instant()) + "/[$LATEST]" + UUID.randomUUID().toString().replace("-", "");
		logs.createLogStream((request) -> request.logGroupName(logGroup).logStreamName(this.stream));
		this.sender = new Thread(this::send, "officebuild-log-group");
		this.sender.setDaemon(true);
		this.sender.start();
	}

	/**
	 * Writes a line now.
	 *
	 * @param line Line.
	 */
	public void write(String line) {
		this.write(Instant.now(this.clock), line);
	}

	/**
	 * Writes a line, at its own time, such as a usage line put back.
	 *
	 * @param time Time of the line.
	 * @param line Line.
	 */
	public void write(Instant time, String line) {
		if (this.isOpen && (line != null) && !line.isEmpty()) {
			this.queue.add(InputLogEvent.builder().timestamp(time.toEpochMilli()).message(line).build());
		}
	}

	/**
	 * Sends the lines written so far, waiting until sent.
	 */
	public synchronized void flush() {
		List<InputLogEvent> events = new ArrayList<>();
		this.queue.drainTo(events);
		events.sort((a, b) -> Long.compare(a.timestamp(), b.timestamp()));
		int start = 0;
		while (start < events.size()) {
			int end = start;
			int bytes = 0;
			while ((end < events.size()) && ((end - start) < MOST_EVENTS)) {
				int size = events.get(end).message().getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 26;
				if ((bytes + size > MOST_BYTES) && (end > start)) {
					break;
				}
				bytes += size;
				end++;
			}
			List<InputLogEvent> batch = events.subList(start, end);
			try {
				this.logs.putLogEvents(
						(request) -> request.logGroupName(this.logGroup).logStreamName(this.stream).logEvents(batch));
			} catch (Exception ex) {
				this.problems.accept("Failed to write " + batch.size() + " lines to " + this.logGroup + ": "
						+ ex.getMessage());
			}
			start = end;
		}
	}

	/**
	 * Sends lines in the background.
	 */
	private void send() {
		while (this.isOpen) {
			try {
				Thread.sleep(INTERVAL_MILLIS);
			} catch (InterruptedException ex) {
				break;
			}
			this.flush();
		}
	}

	@Override
	public void close() {
		this.isOpen = false;
		this.sender.interrupt();
		this.flush();
	}

}
