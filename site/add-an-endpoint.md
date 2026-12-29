# Add an endpoint

You will answer `GET /api/hello/Ada` with `{ "message": "Hello, Ada" }`, in the application you [made](/make-an-application/), and test it.

## Say what happens

An endpoint is one YAML file, named by its path and method. It joins small steps, so the whole of it is read in one place.

`app/src/main/resources/officefloor/rest/api/hello/{name}.GET.yml`

%{snippet|file=tutorials/hello/app/src/main/resources/officefloor/rest/api/hello/{name}.GET.yml}

The first step runs first. `next` names the step after it.

## Write each step

A step is a class with one public method. It asks for what it needs as parameters, and OfficeFloor gives it.

`app/src/main/java/app/hello/CheckName.java`

%{snippet|file=tutorials/hello/app/src/main/java/app/hello/CheckName.java}

`app/src/main/java/app/hello/SayHello.java`

%{snippet|file=tutorials/hello/app/src/main/java/app/hello/SayHello.java}

`Out` hands a value on, and `@Val` takes it, matched by its type. `ObjectResponse` answers with it as JSON.

## Test it

The tests call the application as a browser does, so the same tests run on your computer and against AWS.

`tests/api/hello.spec.ts`

%{snippet|file=tutorials/hello/tests/api/hello.spec.ts}

Then build and test it all:

```bash
mvn install
```

## Going further

The application's `AGENTS.md` has a larger example, `PUT /api/notes/{id}`, with a branch, and errors answered as a 400 and a 404.
[OfficeFloor's tutorials](https://framework.officefloor.net/tutorials/) cover the rest.

Next, [add a component](/add-a-component/).
