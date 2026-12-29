# Add a component

A component gives the application something it would otherwise write itself, such as keeping files or signing people in. Each runs on your computer, and describes its own infrastructure for AWS.

## See what there is

```bash
mvn -pl app officebuild:catalogue
```

It lists each component with what it is for, as one line of JSON, marking those the application already uses. Hosting is always there. For one in full:

```bash
mvn -pl app officebuild:catalogue -Dofficebuild.name=storage
```

The same guides are pages of [OfficeCloud](https://cloud.officefloor.net) and, for signing in, [OfficeAuthentication](https://authentication.officefloor.net).

## Add it

```bash
mvn -pl app officebuild:add -Dofficebuild.name=storage
```

This adds its dependency to `app/pom.xml`, without a version. Then add its lines to `Application.java`, as [its page](https://cloud.officefloor.net/storage/) shows, and use it as a parameter of a step.

## Give it what it needs

A component such as signing in with Google needs settings and secrets. To see what is missing:

```bash
mvn -pl app officebuild:needs -Dofficebuild.name=google
```

* **A setting** is given with `officebuild:setting`, and kept in the application.
* **A secret** is never kept in the application. You give it as you [deploy](/deploy-to-aws/), and it goes straight to your AWS account.

On your computer, neither a real secret nor an account with the provider is needed.

Next, [deploy it to AWS](/deploy-to-aws/).
