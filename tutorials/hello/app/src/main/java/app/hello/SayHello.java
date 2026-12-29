package app.hello;

import net.officefloor.plugin.variable.Val;
import net.officefloor.web.ObjectResponse;

/** Answers with a greeting. */
public class SayHello {

	public record Hello(String message) {
	}

	public void respond(@Val String name, ObjectResponse<Hello> response) {
		response.send(new Hello("Hello, " + name));
	}

}
