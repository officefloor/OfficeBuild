# Make an application

You will have an application running on your computer as it would on AWS, with a front end, a back end and tests. No AWS account is needed.

## What you need

* Java 17 or later, and Maven 3.9
* Node 22, and pnpm
* Docker, which runs AWS Emulator

## Make it

Unpack the template into a folder named after the application, here `my-shop`:

```bash
mvn org.apache.maven.plugins:maven-dependency-plugin:3.8.1:unpack \
  -Dartifact=net.officefloor.build:template:{{version}}:zip \
  -DoutputDirectory=my-shop
cd my-shop
```

In `app/pom.xml`, give it its name, and the AWS Region it will be deployed to:

```xml
<application>my-shop</application>
<region>us-east-1</region>
```

A name is lower case letters, digits and hyphens, starting with a letter, up to 40 long.

## Run it

```bash
./run-local
```

It is at https://localhost:8443 until you press Ctrl+C. The certificate is made on your computer, so your browser asks you to accept it.
The first run takes a few minutes longer, as it builds AWS Emulator's image. The emulator is then kept running, so the next run starts quickly.

## What you have

| Folder | Holds |
| --- | --- |
| `app` | The back end, in Java with [OfficeFloor](https://framework.officefloor.net), run on AWS Lambda. Each API path is a YAML file in `src/main/resources/officefloor/rest` |
| `web` | The front end, in TypeScript with React, TanStack Router and TanStack Query, built by Vite |
| `tests` | Black box tests in Playwright, of the API and of the pages |
| `seed` | The data it starts with each time it runs on your computer. Never deployed |
| `AGENTS.md` | The guide an AI follows to work on it |

`pom.xml` names one version, `officebuild-version`. It decides the version of every component, so no other is named.

## Test it

Install what the tests use, once:

```bash
(cd tests && pnpm install && pnpm exec playwright install chromium)
```

Then build everything and run the tests, against the application running on AWS Emulator with the tests' own data:

```bash
mvn install
```

Next, [add an endpoint](/add-an-endpoint/).
