package net.officefloor.build.run;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * <p>
 * Runs the application's function in a JVM of its own, as Lambda does, taking
 * each event over HTTP on loopback from the local function URL.
 * <p>
 * Uses only the JDK, so it is run beside the application's own class path and
 * never clashes with it. Like Lambda, it handles one event at a time.
 *
 * <pre>
 * java -cp &lt;runner&gt;:&lt;application&gt; FunctionRunner &lt;port&gt; &lt;handler&gt;
 * </pre>
 *
 * @author Daniel Sagenschneider
 */
public class FunctionRunner {

	/**
	 * Path an event is sent to.
	 */
	public static final String INVOKE_PATH = "/invoke";

	/**
	 * Path answering once the function is open.
	 */
	public static final String READY_PATH = "/ready";

	/**
	 * Header carrying why the function failed to start.
	 */
	public static final String FAILURE_HEADER = "X-Officebuild-Failure";

	/**
	 * Lock, so one event is handled at a time.
	 */
	private static final Object lock = new Object();

	/**
	 * Why the function failed to open, or <code>null</code>.
	 */
	private static volatile String failure = null;

	/**
	 * Whether the function is open.
	 */
	private static volatile boolean isOpen = false;

	public static void main(String... args) throws Exception {
		int port = Integer.parseInt(args[0]);
		String handler = args[1];
		int separator = handler.indexOf("::");
		String className = (separator < 0) ? handler : handler.substring(0, separator);
		String methodName = (separator < 0) ? "handleRequest" : handler.substring(separator + 2);

		// Ends with whatever started it, even if it stopped without stopping this,
		// as its end closes this input
		Thread parent = new Thread(() -> {
			try {
				while (System.in.read() >= 0) {
					// Nothing is sent, only the end
				}
			} catch (IOException ex) {
				// Ended
			}
			System.exit(0);
		}, "officebuild-parent");
		parent.setDaemon(true);
		parent.start();

		// Answer from the start, so starting is seen
		Class<?> handlerClass = Class.forName(className);
		Method method = handlerClass.getMethod(methodName, InputStream.class, OutputStream.class);
		Object instance = Modifier.isStatic(method.getModifiers()) ? null
				: handlerClass.getDeclaredConstructor().newInstance();
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
		server.createContext(READY_PATH, (exchange) -> {
			if (failure != null) {
				exchange.getResponseHeaders().add(FAILURE_HEADER, failure.replaceAll("[\\r\\n]+", " "));
				respond(exchange, 500, new byte[0]);
			} else {
				respond(exchange, isOpen ? 200 : 503, new byte[0]);
			}
		});
		server.createContext(INVOKE_PATH, (exchange) -> {
			byte[] event = exchange.getRequestBody().readAllBytes();
			ByteArrayOutputStream response = new ByteArrayOutputStream();
			try {
				synchronized (lock) {
					method.invoke(instance, new ByteArrayInputStream(event), response);
				}
				respond(exchange, 200, response.toByteArray());
			} catch (Exception ex) {
				Throwable cause = (ex.getCause() != null) ? ex.getCause() : ex;
				cause.printStackTrace();
				respond(exchange, 500, new byte[0]);
			}
		});
		server.start();

		// Open the function now, as Lambda's start does, so a failure is seen at once
		try {
			Method open = handlerClass.getMethod("open");
			if (Modifier.isStatic(open.getModifiers())) {
				open.invoke(null);
			}
		} catch (NoSuchMethodException ex) {
			// Opens on its first event
		} catch (Exception ex) {
			Throwable cause = (ex.getCause() != null) ? ex.getCause() : ex;
			cause.printStackTrace();
			failure = String.valueOf(cause.getMessage());
			return;
		}
		isOpen = true;
	}

	private static void respond(HttpExchange exchange, int status, byte[] body) throws java.io.IOException {
		exchange.sendResponseHeaders(status, (body.length == 0) ? -1 : body.length);
		if (body.length > 0) {
			try (OutputStream output = exchange.getResponseBody()) {
				output.write(body);
			}
		}
		exchange.close();
	}

}
