# Add an endpoint

You will answer `GET /api/hello/Ada` with `{ "message": "Hello, Ada" }`, in the application you [made](/make-an-application/), and test it.

## Say what happens

An endpoint is one YAML file, named by its path and method. It joins small steps, so the whole of it is read in one place.

`app/src/main/resources/officefloor/rest/api/hello/{name}.GET.yml`

```yml
# GET /api/hello/{name}
check:
  class: app.hello.CheckName
  next: respond
respond:
  class: app.hello.SayHello
```

The first step runs first. `next` names the step after it.

## Write each step

A step is a class with one public method. It asks for what it needs as parameters, and OfficeFloor gives it.

`app/src/main/java/app/hello/CheckName.java`

```java
package app.hello;

import net.officefloor.plugin.variable.Out;
import net.officefloor.web.HttpPathParameter;

/** Tidies the name, and hands it to the next step. */
public class CheckName {

	public void check(@HttpPathParameter("name") String name, Out<String> tidied) {
		tidied.set(name.trim());
	}

}
```

`app/src/main/java/app/hello/SayHello.java`

```java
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
```

`Out` hands a value on, and `@Val` takes it, matched by its type. `ObjectResponse` answers with it as JSON.

## Test it

The tests call the application as a browser does, so the same tests run on your computer and against AWS.

`tests/api/hello.spec.ts`

```ts
import { expect, test } from '../fixtures';

test('says hello by name', async ({ request }) => {
  const response = await request.get('/api/hello/Ada');
  expect(response.status()).toBe(200);
  expect(await response.json()).toEqual({ message: 'Hello, Ada' });
});
```

Then build and test it all:

```bash
mvn install
```

## Going further

The application's `AGENTS.md` has a larger example, `PUT /api/notes/{id}`, with a branch, and errors answered as a 400 and a 404.
[OfficeFloor's tutorials](https://framework.officefloor.net/tutorials/) cover the rest.

Next, [add a component](/add-a-component/).
