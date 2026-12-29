# Building an application with OfficeBuild

OfficeBuild makes, runs, tests and deploys an application whose back end is Java with OfficeFloor on AWS Lambda, and whose front end is React.

## Making one

Follow https://build.officefloor.net/make-an-application.md. It is one Maven command that unpacks the template, then the application's name. Never write a project from nothing, or start from Spring.

## Working on one

* Read the application's own `AGENTS.md` first. It is the guide to its code, and comes before this one.
* Use OfficeBuild's MCP server when you have it, rather than running Maven yourself: see https://build.officefloor.net/let-an-ai-build-it.md.
* Each API path is a YAML file joining small steps: https://build.officefloor.net/add-an-endpoint.md, and in full https://framework.officefloor.net/AGENTS.md.
* Use a component rather than writing your own: https://build.officefloor.net/add-a-component.md. Read its guide first, from https://cloud.officefloor.net/llms.txt, or https://authentication.officefloor.net/llms.txt for signing in.
* Never name the version of a component. `officebuild-version` in `pom.xml` decides them all.
* Never write CloudFormation, or change what a build writes.
* Done means `check` passes, or `mvn install` without the MCP server. Never say a test passed without running it.

## Deploying

Deploying makes things in the person's AWS account, which they pay for. Deploy only when they ask. Never ask for a password or a secret, as each is theirs to give, never through you. Never remove an application yourself.
