# OfficeBuild

Tools to build, try locally and deploy OfficeFloor applications made from OfficeCloud and the other Office components: the Maven goals that assemble, deploy, remove and add users, the deployer, and the MCP servers.

Public repository: https://github.com/officefloor/OfficeBuild. Licence: Apache 2.0.

## Read first

* [docs/design.md](docs/design.md): this repository's design, starting with the component catalogue the MCP server gives the AI.

The other decisions and design are still in OfficeCloud, locally `~/OfficeCloud`:

* `docs/decisions.md`: the Decided row "The ecosystem", and open questions 44 on the key command, 45 on setting up AWS accounts, 47 on AI assisted setup, and 48 on the MCP server.
* `docs/design.md`: deployment with CloudFormation, and the module layout, which still describes these modules.
* `CLAUDE.md`: the rules, which apply here too.

## Where this fits

| Layer | Repository | Holds |
| --- | --- | --- |
| Framework | `~/OfficeFloor` | Builds any application on its own |
| Components | `~/OfficeCloud`, `~/OfficePayment`, later others such as OfficeBooking | Capabilities applications are made from. OfficeCloud also holds the CloudFormation model, `officecloud:describe`, and AWS Emulator's set up for tests |
| Tools | `~/OfficeBuild`, this repository | Assembling, deploying, the MCP servers, running applications locally on AWS Emulator, and setting up AWS accounts |
| Assistant | `~/OfficeAssistant` | The assistant image people use. Contains these tools in its container and provides the web interface. Has no MCP server of its own |
| AI | `~/OfficeAI_Claude`, `~/OfficeAI_Antigravity`, `~/OfficeAI_Copilot` | One image for each AI provider. OfficeAssistant drives the chosen one through its agent interface |
| Bootstrap | `~/OfficeBootstrap` | Installs Docker and xpra, starts the OfficeAssistant and AI containers, and shows the browser |

* OfficeBuild provides the MCP server, `officebuild_mcp`, and the command line tools. OfficeAssistant contains them in its image and provides the web interface that drives them. OfficeAssistant has no MCP server of its own.
* OfficeBuild depends on OfficeCloud. OfficeCloud never depends on OfficeBuild, and its tests never need it.
* OfficeBuild must stay general purpose. Any OfficeFloor developer can use it without OfficeAssistant. It never depends on OfficeAssistant.
* The contract with the components is the definition each writes into `.officecloud/component.json` while building, in the format of OfficeCloud's `officecloud_cloudformation`. Read it, never change it here.

## Names kept from OfficeCloud

Moved from OfficeCloud on 1 December 2026, from commit `63cdcd3`. Packages, artifacts, classes, the goal prefix and the `-D` properties became `officebuild`. These stay `officecloud`, as they are contracts with the components or with what is already deployed:

* The `.officecloud` definitions, and the `officecloud.json` settings file naming each component's MCP server.
* The component MCP tools `officecloud_build` and `officecloud_test`, and the `officecloud-vite-mcp` server.
* The environment variables `OFFICECLOUD_SECRET_*`, `OFFICECLOUD_ADMINISTRATOR_*` and `OFFICECLOUD_USER_*`.
* The `officecloud-` names given to resources in AWS.

## Rules

The rules of OfficeCloud apply here too: see `~/OfficeCloud/CLAUDE.md`. In particular:

* **No SAM, CDK or AWS command line** at deployment. Plain CloudFormation, deployed from Java through change sets.
* **Secrets never appear** in logs, error messages, `toString` output, code, templates or repositories.
* **Passwords never pass through the AI model.** The person types them on a page of the MCP server's own.
* **Nothing costs money** without the person approving it first.
* **All dependencies must be Apache 2.0 compatible.** No telemetry.
* Java 17, with tabs. Match the surrounding style.
* The same writing style for documents and replies: short sentences, no dashes in prose, plain words.

## Building

* `build-local.sh` builds this repository and puts what it makes where local development takes it from, running no tests. `test-local.sh` runs its tests, against every part as built locally. OfficeBootstrap's `build-all.sh` runs them for every repository, in order, so how this repository builds and tests is decided here, in these two scripts.
* Install OfficeCloud first: `mvn -f ~/OfficeCloud/bom/pom.xml install`. Then the template, `mvn -f ~/OfficeTemplate/release/pom.xml install`, which `PlatformTemplateTest` seeds. Then `mvn -f bom/pom.xml install` here.
* Versions applications use, such as OfficeCloud's, are in `platform/pom.xml`, the platform BOM applications import. It is the parent of `bom/pom.xml`, which adds only the tools' own dependencies. Never add those to the platform. See [docs/design.md](docs/design.md).
* Tests of the deployer and the plugin run against AWS Emulator in Docker, started through OfficeCloud's `officecloud_awsemulator`.
* `~/OfficeCloudCheck` is the end to end check. Run its `mvn verify` after changes here.

## Status

The platform BOM, `net.officefloor.build:platform`, importing OfficeCloud's BOM. `officebuild_deployer`, `officebuild_maven_plugin` with `assemble`, `deploy`, `destroy`, `user`, `push`, `fetch` and `deployed`, which keep the code in a CodeCommit repository that no stack holds, so no stack's change touches it, and `destroy` removes it only when asked, and read what is deployed, see The code's repository in [docs/design.md](docs/design.md), and `officebuild_mcp`, moved from OfficeCloud with their tests. `officebuild:describe` runs OfficeCloud's `officecloud:describe` at the platform's version, so applications name only OfficeBuild's version. OfficeCloudCheck uses the platform and this one plugin. OfficeAssistant contains `officebuild_mcp` and the command line tools in its image, and starts the MCP server over HTTP on 7879 for the AI container, with `--prototyping` while the person prototypes, where `build` runs no tests and `check` and `request` are not offered. `request` sends one request to the application `run` started, as `signed_out` or a seed user it signs in itself, for attacking it while releasing: see Attacking the application in [docs/design.md](docs/design.md). The template, OfficeTemplate, is packaged as `net.officefloor.build:template:<version>:zip`, named by the platform, with its coordinates in `Template`, but not released. `Seeding` seeds an application from it and renames one, and `PlatformTemplateTest` checks the template names the platform's Vite plugin, so needs the template in the local Maven repository: install it with `mvn -f release/pom.xml install` in OfficeTemplate. The operations stack, `<application>-operations`, runs from the code's repository, made before it, and holds the release pipeline, deploying the `release` branch only when a run is started, the boundary of the application's roles, and the roles that deploy it, made and read by `officebuild:operations`, with the build image of each platform version built by `build-image/build.sh`: see The operations stack in [docs/design.md](docs/design.md). See Building it in OfficeAssistant's `docs/lifecycle.md` for the order of what comes next. `officebuild_run` runs an application locally on AWS Emulator, kept running between runs, the one way for `officebuild:run`, the black box tests' `LocalRunExtension` and an IDE's `RunLocally`. It keeps what the person does in the usage file of the prompt tried, and `officebuild:usage` asks its log group. The MCP tools `run`, `stop` and `usage` use them: see Running locally in [docs/design.md](docs/design.md). `officebuild:costs` keeps the account's costs in a file, so far `billing_page` for an account from AWS's new sign up, and the MCP tool `costs` reads only that file, given with `--costs`: see Running costs in [docs/design.md](docs/design.md). `officebuild:catalogue` lists the components of the BOMs an application imports, read from the jars of each BOM with `officecloud.catalogue`, marking those already on its dependency tree, and `officebuild:add` adds one to its `pom.xml`. The MCP tools `list_components`, `describe_component` and `add_component` use them, and `add_component`, `provide`, `component_values` and `remove_component` run a component's plug in with `install`, `setting`, `values` and `remove`, and, for OfficeAssistant's page while going live, never the AI, `secrets`, `provide-secret`, `sign-in-ways` and `add-administrator` take what the person gives straight to AWS or the live application, and `CatalogueTemplateTest` needs the template and OfficeCloud in the local Maven repository: see The component catalogue in [docs/design.md](docs/design.md). `officebuild_quality` checks the quality of an application's code with rules held there, PMD for the back end, Prettier then ESLint for the front end, and `dsql-lint` for the database's migrations, run by `officebuild:quality` and by `check` once the tests pass: see Code quality in [docs/design.md](docs/design.md). It also works out how much of a change the tests ran, which `check` answers given `since`: see Coverage in [docs/design.md](docs/design.md). Its front end checker, `officebuild_quality/web`, is a pnpm package with its own tests, installed by `test-local.sh` for the tests that run it. Next: OfficeAssistant's web interface to the MCP server, and its own design document, moving the parts of OfficeCloud's design that describe these modules.

Commit directly to `main`, only when asked.
