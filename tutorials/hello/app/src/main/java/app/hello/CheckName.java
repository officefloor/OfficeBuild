package app.hello;

import net.officefloor.plugin.variable.Out;
import net.officefloor.web.HttpPathParameter;

/** Tidies the name, and hands it to the next step. */
public class CheckName {

	public void check(@HttpPathParameter("name") String name, Out<String> tidied) {
		tidied.set(name.trim());
	}

}
