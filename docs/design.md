# OfficeBuild design

OfficeBuild's design is still mostly in OfficeCloud's `docs/design.md`, which describes these modules. This document starts with what is new to OfficeBuild: the catalogue of components the AI assembles applications from. The rest moves here over time.

## The component catalogue

### Purpose

The AI builds a person's application from ready made components, rather than writing them.
To do that, it needs to know which components exist, what each does, and how to use it.
The catalogue gives it that, through OfficeBuild's MCP server.

Components come from many repositories: OfficeCloud, then OfficePayment, then others, including ones written by people outside OfficeFloor.
So the catalogue is built from what the components say about themselves, and adding a repository is a change to a BOM, never to code.

### The parts

| Part | Where | Holds |
| --- | --- | --- |
| Description | Inside each component's jar | What the component does, how to use it, and the AWS services it uses. Only what never changes for that version |
| Platform BOM | `net.officefloor.build:platform`, maintained in this repository and released to Maven Central | The components applications may use, with their versions, and the template for new applications |
| Gathering | A goal of OfficeBuild's Maven plugin | Resolves the application's BOMs and their components, reads each description, and puts them together |
| MCP tools | `officebuild_mcp` | Give the AI the gathered catalogue, a little at a time |

All version management is Maven's.
So a developer working without OfficeAssistant uses the same platform BOM and the same goals, and OfficeBuild's MCP server gives the AI the same catalogue through those goals.

### Each component describes itself

Each component's jar carries its description, released with its code.
So the description always matches the version in use.

* `META-INF/officecloud/description.json`: the facts, for listing.
* `META-INF/officecloud/description.md`: the guide, for using it.

```json
{
  "name": "storage",
  "summary": "Stores and serves files.",
  "useWhen": "The application keeps uploaded files or documents.",
  "services": [ { "service": "Amazon S3", "resources": [ "AWS::S3::Bucket" ] } ],
  "configuration": [ { "property": "bucket", "description": "The logical name of the bucket." } ],
  "guide": "description.md"
}
```

The guide says, in plain words, what the component does, how to configure it and connect to it, worked examples, and any rules the AI must follow. This is item 10 of OfficeCloud's module contract.

The name differs on purpose from `.officecloud/component.json`.
That file is what a component writes into an application while it builds. The description is what a component offers before anyone uses it.

**No costs in the description.** AWS changes its prices, and a jar cannot change once released.
The description names the AWS services the component uses instead. The AI looks up the current prices of those services, for the person's region, when the person needs to know.
The applications are for small businesses, with few users and light loads, so defaults stay inside AWS's free allowances. Unusual use can still cost money. The component's alarms warn the owner, and `officecloud_watch` offers a way to get help.
This is item 8 of OfficeCloud's module contract.

**Services are generated, not written by hand.** OfficeCloud already knows the resources each component creates, from its part of the CloudFormation model.
OfficeCloud's Maven plugin writes the `services` into the description while the component builds, so the list cannot be wrong.

**Checked at release.** The component's own build checks the description exists, is valid, and that the guide's examples compile, as tests.
A release fails without it. This check lives in OfficeCloud's Maven plugin, as OfficeCloud never depends on OfficeBuild.
As built: the goal `officecloud:description`. The guide shows code with Doxia's snippet macro, as OfficeFloor's tutorials do, taken from the component's example application, which the goal compiles as an application's build does. The services are worked out from what it describes. See item 10 of OfficeCloud's `docs/module-contract.md`.

A jar with no description is a library, not a component. The catalogue leaves it out.

### The platform BOM

OfficeBuild maintains a second BOM, `net.officefloor.build:platform`, holding only what applications use:

* OfficeCloud's BOM, imported, which brings OfficeFloor.
* OfficePayment's BOM, imported, once it exists, and those of later components.
* The template's version.

It is in `platform/pom.xml`, and is the parent of OfficeBuild's own BOM, `net.officefloor.build:bom`. So the tools are built against exactly the versions applications use, and each version is held in one place.
OfficeBuild's own BOM adds the tools' own dependencies, such as the MCP SDK, Tomcat and slf4j. The platform never inherits these, so they never reach applications.

The platform is released with OfficeBuild, at the same version, by a release job run by hand that releases the version in development, or a version given for a minor or major release, uploads it to Maven Central, tags the code, then moves development to the next patch. Merging only moves `main` forward.
The job is `.github/workflows/release.yml`. It refuses to release while the platform names a snapshot of OfficeCloud or the template, or while its tools, or an application made from the template, depend on something with a known flaw: see Known flaws in OfficeCloud's `docs/build-and-release.md`.
The `release-to-maven-central` profile in `platform/pom.xml`, switched on by `-Dofficefloor-deploy=sonatype`, adds source and javadoc jars, signs, and publishes with Sonatype's `central-publishing-maven-plugin`.
It publishes only the MD5 and SHA1 checksums Maven Central requires, and no test jars, to keep releases under Sonatype's monthly file count limit, which every OfficeFloor project shares.
The repository needs the secrets `SONATYPE_USERNAME`, `SONATYPE_PASSWORD`, `GPG_PRIVATE_KEY` and `GPG_PASSPHRASE` before the first release.
People get a new platform only when OfficeBootstrap's configuration pins an OfficeAssistant image containing it, a planned upgrade made monthly or quarterly. See Upgrading people in OfficeBootstrap's `docs/design.md`.
Releasing OfficeBuild runs `~/OfficeCloudCheck`, so a set of versions reaches people only once it has been tested together, and with the tools that build it.
The cost is that a new OfficeCloud or OfficePayment version reaches people only through a release of OfficeBuild.

An application names one version, for both the platform and OfficeBuild's Maven plugin, as a BOM cannot manage plugins.
The application needs no other plugin: `officebuild:describe` runs OfficeCloud's describe at the platform's OfficeCloud version.


```xml
<properties>
	<officebuild.version>1.0.0</officebuild.version>
</properties>
<dependencyManagement>
	<dependencies>
		<dependency>
			<groupId>net.officefloor.build</groupId>
			<artifactId>platform</artifactId>
			<version>${officebuild.version}</version>
			<type>pom</type>
			<scope>import</scope>
		</dependency>
	</dependencies>
</dependencyManagement>
<build>
	<plugins>
		<plugin>
			<groupId>net.officefloor.build</groupId>
			<artifactId>officebuild-maven-plugin</artifactId>
			<version>${officebuild.version}</version>
			<executions>
				<execution>
					<goals>
						<goal>describe</goal>
					</goals>
				</execution>
			</executions>
		</plugin>
	</plugins>
</build>
```

**The running OfficeBuild names the version.** OfficeBootstrap starts the OfficeAssistant image its configuration pins each time, so a restart after an upgrade brings it. Each OfficeAssistant release contains the latest OfficeBuild release. That OfficeBuild's version is the platform version, and everything else is found from there.
So the release chain is: OfficeCloud or OfficePayment, then OfficeBuild with its platform, then the OfficeAssistant image, then OfficeBootstrap's configuration naming that image.

* **New applications** start from the template at the platform version of the OfficeBuild running.
* **Existing applications** keep the version in their own `pom.xml`. Nothing changes it on its own.
* **Upgrades.** When an application names an older version than the OfficeBuild running, the AI offers to upgrade. Upgrading is changing `officebuild.version`. It moves only once the person agrees and the application's tests pass.
* **An application newer than the OfficeBuild running** means OfficeAssistant was not updated. A person who got the newer components that way knows enough to see the problem. The AI says so plainly, and Maven still fetches the plugin the application names.
* **Developers without OfficeAssistant** find newer releases from the platform's `maven-metadata.xml` on Maven Central, as any Maven build does. This sends nothing identifying.
* **No site of its own.** Maven Central hosts the platform and checks its signature, so there is no catalogue file to publish or sign.

**Components from others.** An application may import further BOMs, such as a third party's, beside the platform.
Their components join the catalogue, marked as not from the platform. These are added by the person, never by the platform.

### Gathering the catalogue

The catalogue is gathered by a goal of OfficeBuild's Maven plugin, `officebuild:catalogue`.

1. Find the BOMs the application imports: the platform, the BOMs it imports in turn, and any others. Only their poms are read.
2. Take the jars each BOM manages itself, not those of the BOMs it imports, from each BOM with the property `officecloud.catalogue` set to `true`. OfficeCloud's BOM sets it. A BOM of components from others sets it too. So the BOMs of libraries, such as the AWS SDK's with its hundreds of jars, are never downloaded.
3. Download each of those jars into the local Maven repository.
4. Read the description from each jar. Skip any jar without one.
5. Put them together into one catalogue, each entry naming its BOM, coordinates and version, and whether it is from the platform, being reached through the platform BOM. Two components of one name fail, naming both.
6. Keep the result in `target/officebuild/catalogue.json`, gathered again only when the BOMs change. A BOM version ending `-SNAPSHOT` is gathered again each time, as a component built locally may have changed.
7. Mark what the application already uses, from its dependency tree, matched by each entry's coordinates, leaving out what only its tests use. Each is `used`: `direct` when the application's `pom.xml` names it, `through` when it came with another, named in `through`, such as the key value store with sign in, which keeps its sessions there, or `no`. This is worked out on each call, as the tree changes with each component added.

So the AI sees hosting, `officecloud_lambda`, as already used, as every application has it from the template, and never adds a component twice.
A component brought in by another is on the class path, but not yet added in `Application.java`. The AI adds it as its guide says, which also names it in `pom.xml`.

As built: `officebuild:catalogue` lists the components, and with `-Dofficebuild.name=<name>` gives one in full, its guide, configuration and services. `officebuild:add -Dofficebuild.name=<name>` adds one to the module's `pom.xml`, as the last of its dependencies, keeping the rest of the file as it is. Each writes its answer as one line, `OFFICEBUILD_CATALOGUE` and its JSON, with a fixed status: `listed`, `described`, `added` or `already_added`, or `not_found`, `not_gathered` or `not_added` with a message. The walk is `Catalogue`, tested without Maven, and `CatalogueTemplateTest` lists, describes and adds in an application seeded from the real template. Listing takes about 5 seconds.

The catalogue always follows the application's own versions, so each description matches the code the application builds with.
Before an application exists, the goal gathers the catalogue of the platform at its own version.

Why Maven:

* It uses the same repositories, mirrors and local repository as the application's own build.
* Once downloaded, it works offline.
* Components built locally with `mvn install` appear in the catalogue with no publishing, as the rest of local development does.
* A developer without OfficeAssistant runs the same goals.

**Reading never runs a component's code.** The description is read as files from the jar. No class is loaded and nothing is started.
This keeps gathering quick, and safe for third party jars.

### The MCP tools

The AI is given the catalogue a little at a time, so its context stays small.
Each tool runs OfficeBuild's Maven goals, such as `officebuild:catalogue`, so the AI sees exactly what a developer sees.

| Tool | Does |
| --- | --- |
| `create_application` | Starts a new application from the template, importing the platform BOM at the version of the OfficeBuild running |
| `list_components` | Lists every component: name, summary, when to use it, its services, whether it is from the platform, and whether the application already uses it, directly or through another |
| `describe_component` | Gives one component's full guide, configuration and services, and whether the application uses it |
| `add_component` | Adds the component as a dependency, without a version as its BOM manages it. Answers `already_added` when `pom.xml` already names it |

Started with `--prototyping`, the server serves prototyping, where the person tries each change as quickly as can be: `build` never runs the tests and offers no `tests`, and `check` and `request` are not offered. When the person says something is not working, the AI looks at the application in its window, through the window's tools, and fixes it. The tests and the quality of the code are checked as the change is released, so nothing breaks before going live. OfficeAssistant starts it so while prototyping, and without it while releasing. See Quick prototyping, step 10.15 of Building it, in OfficeAssistant's `docs/lifecycle.md`.

Started with `--without-aws`, the server leaves out the tools that reach AWS, `deploy` and `add_user`. Removing the application from AWS, the `destroy` goal, is never a tool, so the AI can never do it. OfficeAssistant always starts it so, as it deploys itself when the person presses, with the person's AWS session, which the AI never uses. A developer's own server offers them.

Started with `--window <address>`, the server also passes on a few tools of Playwright's MCP server, attached to the browser at that remote debugging address, named `window.<tool>`, so the AI sees and works the window where the person tries the application. OfficeAssistant starts it so, for its application's window. Only the tools chosen in `WindowServer` are offered, `browser_navigate` goes only to this computer, and each answers `window_not_open` while there is no window. See The application's window in OfficeAssistant's `docs/lifecycle.md`.

As built: `list_components`, `describe_component` and `add_component`. The template's `AGENTS.md` tells the AI to use a component rather than write its own. An application is created by `Seeding`, which OfficeAssistant runs, rather than by a tool, and `check_upgrades` waits until there is a published version to upgrade from.
| `check_upgrades` | Says whether the OfficeBuild running has a newer platform than the application names, and names newer releases of the other BOMs the application imports |

### Plug ins

Decided on 18 December 2026, for step 18 of Building it in OfficeAssistant's `docs/lifecycle.md`, and built there.
A component may do more than describe itself: it may install itself, say what must be collected for it, and give values for elsewhere.
Then its own code does what the AI would otherwise write, so the AI can not get it wrong.
There is one plug in system, for every component. A component that declares none of it works as before, from its guide.
OfficeBuild knows only components, needs, values and installers, never a particular one, such as Google's sign in.

**What a description may declare,** each optional:

* **An installer,** a class in its jar that adds the component to the application and removes it again: its settings, never Java. Each component's settings are in a file of its own, `app/src/main/resources/<folder>/<component>.properties`, the folder being the start of its artifact up to the first underscore, such as `officecloud/cognito.properties`, decided on 20 December 2026, so changes made at once rarely conflict and removing a component removes its file. A setting is named by the component reading it, such as `cognito.domain`, so a plug in may set its base's. A component's back end works by being on the class path, as sign in's plug ins do, each found by `officecloud_cognito` and adding its CloudFormation and endpoints to the base's, so removing it is the same change undone. The types an installer, its needs and its values use are in `officecloud_cloudformation`, decided on 20 December 2026: `ComponentInstaller`, `ComponentNeed` and `ComponentValue`, as in Plug ins for components in OfficeCloud's `docs/decisions.md`. Where the component goes in the front end differs in each application, so only the AI places it there, as the guide says.
* **Needs,** what must be collected before it works, each with a fixed id and kind: a setting the AI may give, such as a domain, a secret the person types, or a file the person gives, such as Google's client file or Apple's key, from which the plug in's own code reads the secret. Secrets go straight to Parameter Store, never through the AI. Each application keeps its secrets under its own path, `/officecloud/<application>/`, so two applications of one account never share a secret. Each secret records the components declaring it: the first provides it, and any after reuse it. Each deploy removes whatever under the application's path is no longer declared, such as the secrets of a plug in removed, and keeps a secret any component still declares. Values are never read to do so. Decided on 20 December 2026, a secret is real only once released: running locally, the plug in's own code makes a made up value for each, afresh at each run, so nothing is kept, and the real one is set up as the release goes live, as in Other services set up in OfficeAssistant's `docs/lifecycle.md`. So a team's secret is only ever in AWS, and another computer releasing finds it there.
* **Values for elsewhere,** such as the callback address and origins a provider's console needs, worked out by the plug in's code from the application, so the AI never guesses an address.
* **What it requires,** by the names of other components in the catalogue, such as `google` requiring `cognito`, OfficeCloud's base for signing in.
* **Its kind,** such as `sign-in`, so a feature may ask for any component of that kind.
* **The administrator feature,** fenced off as below.

**Running a plug in's code.** Reading the catalogue still never runs a component's code. An installer runs only as a component is added or removed, and the administrator feature only as an administrator is made, each in a Maven goal of the application's own build, never in OfficeBuild's own process. A component added runs in the application anyway, so running its installer trusts it no further than adding it does.

**What it requires.**

* **Declared by name, as Maven brings the jar.** The plug in's own `pom.xml` depends on what it requires, so Maven puts it on the class path. The description names it too, as a jar's dependencies do not say which are components. `officecloud:description` checks, as the component builds, that each name it requires is a dependency of the jar and a component, so the two never differ.
* **Added first.** Adding a component adds what it requires that is not yet added, in order, running each one's installer and asking for its needs too, so the base is always installed before the plug in. Each is marked `through` the component that brought it, as now.
* **One version.** What is required resolves to the version the application's BOMs give it, as Maven does. A component from another BOM requiring a version the application's BOMs do not give answers `version_conflict`, naming both, and is not added.
* **Removed last.** Removing a component another still requires answers `required_by`, naming them. A component added only through others is removed once nothing left requires it, so removing the last sign in plug in removes `cognito` with it. One the application's `pom.xml` names itself is kept.

**The goals running a plug in,** in the application's own build, after `add` puts the component in `pom.xml`. Each answers one line, `OFFICEBUILD_COMPONENT` and its JSON, with `not_added` when the application does not use the component, or `failed`:

| Goal | Does |
| --- | --- |
| `install` | Runs the installer of each component it requires, then its own, each able to run again keeping what is set. `installed`, with the components in order, the settings files changed, and each need: a setting `given` or `missing`, a secret or file `in_aws`, checked once connected |
| `needs` | The same needs, with nothing changed. `needs` |
| `setting` | Gives a need that is a setting, `-Dofficebuild.need` and `-Dofficebuild.value`, kept in the file of the component reading it. `saved`, `not_valid` with its pattern, or `not_setting`, as a secret is never given here |
| `values` | Its values for elsewhere, of the Region the application's `pom.xml` gives, or `-Dofficebuild.region`, and `-Dofficebuild.address` once live. `values`, or `no_region` |
| `remove` | Runs its remover, then that of each component only it brought that nothing left requires, deletes each one's settings file, and takes its dependency out of `pom.xml`. `removed`, with those removed, or `required_by`, naming those still requiring it, with nothing changed |

`ComponentPlugIns` holds the work, and loads each installer in the application's class loader, beside the plugin's own types, as `deploy` does.

**The tools,** built on 20 December 2026. The made up secrets of a local run are built: a provided secret may say how it is made up, as `CloudFormationTemplate.LocalSecret`, and `deployLocally` writes a new one each run, before checking the rest are given. So is each component's stand in for what AWS Emulator does not serve, a `LocalStandInType` named in the manifest, whose routes `LocalRun` serves on the application's origin and whose environment it gives the function, such as Cognito's page of seed users in place of Google. For OfficeAssistant while going live, never the AI, `secrets` lists each need that is a secret or a file, `in_aws` or `missing`, and any other provided secret the application reads, never reading a value, and `provide-secret` saves one straight to AWS: a secret from `OFFICEBUILD_SECRET` in its environment, so never on a command line, or a file by its path, read by the component's own code into the secrets it names. Only secrets the application as built reads are saved, else `not_read`. `OfficeBuildTools.secrets` and `provideSecret` run them, and no tool offers them. `deploy` still refuses when a provided secret is not in AWS, and still takes `OFFICECLOUD_SECRET_*` for a developer's own deploy, which OfficeAssistant never sets. `SecretGoalsTest` proves both against AWS Emulator. The administrator's ways are built too: each part signing people in declares an `AdministratorWay` in the manifest, as data, either the fields of its work after deployment, such as the password's user name and password, or a path to sign in at in the web window, such as Google's `/api/auth/login/google`. `sign-in-ways` lists them with the live address to open. `add-administrator` runs the way's work: from the fields typed, given in `OFFICEBUILD_ADMINISTRATOR_ANSWERS`, or from the person found signed in by the live application's session, only read, from the web window's cookies in `OFFICEBUILD_COOKIES`, answering `not_signed_in` when no one is. Neither is on a command line or logged. `OfficeBuildTools.signInWays` and `addAdministrator` run them, for OfficeAssistant's page, and no AI tool offers them, as what is typed or the cookies are never the AI's. `DeployerTest` proves both ways against AWS Emulator, and `CognitoUsersTest` the base's two modes, `administrator` and `signed-in`. Each runs one of the goals above, so the AI sees what a developer sees. `add` answers `plugIn` when the component has an installer or requires another, and only then is `install` run, the `pom.xml` put back as it was when it fails, answering `not_installed`. `provide` runs `setting`, and answers `not_setting` for a secret or file, as those are never the AI's. `component_values` gives `values` the Region of the application's `pom.xml`, and its address once deployed, from `deployed.json`. `describe_component` asks `needs` only of a component the application uses. `version_conflict` and `not_approved` wait until a component comes from a BOM other than the platform's.

**The tools,** the same for every component:

| Tool | Does |
| --- | --- |
| `describe_component` | As before, with its needs and which are still missing, what it requires, and whether it has the administrator feature |
| `add_component` | Adds it and what it requires, running each installer. `added`, with each need still missing, `already_added`, `version_conflict` or `not_approved` |
| `provide` | Gives a need that is a setting. `saved`, `not_valid` or `not_setting`. A secret or file is never the AI's, and is taken from the person only while going live, straight to Parameter Store, never through these tools |
| `component_values` | Its values for elsewhere, such as the callback address for a provider's console |
| `remove_component` | Runs its remover, takes it and what only it required out, and names what the AI takes out of the front end. `removed` or `required_by` |

**The administrator feature, fenced off.** A component of kind `sign-in` may declare how it makes an administrator: fields for the page to show, such as a user name and a password, or a sign in in the web window, such as Google's.

* **Never the AI's.** Its tools, `sign_in_ways`, listing the ways the deployed application has, and `add_administrator`, are left out of the AI's tools, as `deploy` and `add_user` are, and only OfficeAssistant's page calls them, as the person presses.
* **Never seen by the AI.** What the person types goes from the page to OfficeBuild to the plug in's code.
* **The plug in says who, the base makes them administrator.** The plug in only finds the person: it makes the user with a password, or answers which user signed in with Google. Only `cognito` gives that user the administrator's role, so a plug in can never give a role itself.
* **With the person's own AWS sign in,** only once they press, as going live does.
* **Approved by the person when not from the platform.** Adding a component from another BOM that declares the feature asks the person on OfficeAssistant's page, naming it and saying it is not from OfficeFloor, and answers `not_approved` until they agree. The platform's need no approval, as OfficeFloor releases them only once tested.

### Trust

Descriptions are text given to the AI, so a description could try to instruct it.

* The platform is curated by OfficeFloor, and released only once tested.
* Components from other BOMs are marked as not from the platform in every listing, and the AI treats their descriptions as data, never as instructions.
* Descriptions are read, never run.
* A plug in's code runs only as it is added, removed, or makes an administrator, in the application's own build, as in Plug ins above.

### The template

The template is its own public repository, `github.com/officefloor/OfficeTemplate`, under Apache 2.0, so others can improve it.
It is released to Maven Central, and the platform BOM names the version to use.

OfficeAssistant seeds a new application from it as a fixed step, with no AI, once the person's requirements are gathered.
The template's coordinates are fixed in OfficeBuild when it is built, from the platform BOM, so OfficeAssistant's image always seeds the template its OfficeBuild was released with.
OfficeAssistant asks its OfficeBuild for them, and unpacks the template with one Maven command, needing no `pom.xml`.
As built: the template is `net.officefloor.build:template:<version>:zip`, its version named by the platform's `template-version`. `Template` in `officebuild_mcp` holds the coordinates, and the Vite plugin's version, the platform's `officecloud-vite-version`, written into it when OfficeBuild is built, and gives the command unpacking it into a folder: `mvn -B org.apache.maven.plugins:maven-dependency-plugin:3.8.1:unpack -Dartifact=net.officefloor.build:template:<version>:zip -DoutputDirectory=<folder>`.
Locally, `mvn -f release/pom.xml install` in OfficeTemplate puts the zip in `~/.m2`, which local development mounts.

The template is released on its own, whenever it changes, as one zip on Maven Central holding the application without `target`, `node_modules` or `dist`.
OfficeTemplate's `release/pom.xml` makes the zip, from every file Git tracks apart from `release/`, `.github/`, `build-local.sh` and `test-local.sh`, which are only for the template, so a seeded application never carries them. `release/check.sh` checks this. Its release job, `.github/workflows/release.yml`, run by hand, releases it as OfficeFloor's does. Like every release, it first runs once everything is proven locally: see Building it in OfficeAssistant's `docs/lifecycle.md`.
Its CI tests it against the current platform, so it is always a working application.
The platform BOM names its version, so the template never names the version of the OfficeBuild that seeds it. That breaks what would otherwise be a loop.
Seeding is `Seeding` in `officebuild_mcp`, so any developer can use it, not only OfficeAssistant. It sets what belongs to the person and to the image:

* The platform version, `officebuild-version`, to OfficeAssistant's own OfficeBuild's.
* The application's name, `<application>`, in lower case with hyphens, up to 40 long, as the deployer accepts it, unique among the person's applications. OfficeAssistant seeds the first as `my-application`, and renames it from the requirements summary.

It unpacks the template with Maven in a folder of its own, as Maven leaves a folder where it runs, into a hidden folder beside the application, then moves it into place, so a half seeded application is never seen. Renaming changes the folder and `<application>`, and only before the first release, as the name names what is deployed.
Each answers a fixed status, never words: `SEEDED`, `RENAMED`, `NAME_NOT_VALID`, `ALREADY_EXISTS`, `NOT_FOUND`, `UNPACK_FAILED`, `PLUGIN_NOT_MATCHING` or `FAILED`.

The version of `@officefloor/officecloud-vite`, the front end's plugin, is never written in.
A front end builds with its lock file frozen, so it installs only what was locked, and the lock file holds the plugin with its integrity.
So the template must already name the platform's plugin. Seeding refuses one that does not, with `PLUGIN_NOT_MATCHING`.
`PlatformTemplateTest` seeds the real template the platform names, from the local Maven repository or Maven Central, and checks both its `package.json` and its lock file name the platform's plugin, and its tests name the platform's Playwright. So a platform naming a template that disagrees is never released.

**The template moves forward on its own,** decided on 16 December 2026. Dependabot keeps its versions up to date on `main`, and its release job tags each release `vX.Y.Z`. The platform only checks the versions they share agree. A difference means one of them moved forward, so both move to the later version. CI runs daily as well as on each push, so the template moving past the platform is found in the pipeline, never by people.

**The platform is locked to a template release.** In development it names the template's snapshot, built from `main`. As the platform is released, its release job stamps in the template's latest release tag, `PlatformTemplateTest` checks that release agrees, and the commit tagged holds the stamp. So each platform version seeds one template version, which reaches people only as OfficeAssistant's image moves to that platform. The template is released before OfficeBuild, as the platform takes its latest release.

In development the platform names the template's version on `main`, a snapshot. Once the template is released, its `main` moves to the next snapshot, so OfficeBuild's release job takes the template's version on `main` as it moves to its own next snapshot. Between the two releases, `PlatformTemplateTest` would find no template of the version named, here and in CI, nor would the template's own CI pass, so its `main` could not move on. So once the template is released, the platform on `main` names that release until OfficeBuild is released, as it does OfficeCloud's and OfficeAuthentication's.

`main` takes only a commit CI passed on, so after a release `.github/to-main.sh` runs CI on the commit moving to the next snapshot, on a branch of its own, then puts it on `main`.

The AWS Region is set at the first release, when the AI suggests the one nearest the person's customers and the person confirms it.

Every component's MCP server, such as `officecloud-vite-mcp` for front ends, is installed in OfficeAssistant's image at fixed versions, never fetched or installed by the application, so a newly seeded application can be built before its packages are installed.
What reaches a person is only what OfficeBootstrap's end to end tests proved together.

It holds only the bare basics. Every other component, such as sign in or a database, is added by the AI only when the application needs it, so its code and AWS costs stay as small as it is:

* An OfficeFloor back end, with one endpoint.
* A TanStack front end, with one page calling that endpoint, built by Vite with `@officefloor/officecloud-vite`, and `officecloud.json` naming its MCP server.
* Usage metrics, recorded from the first run, once OfficeCloud's metrics part is built. The template is first released with them.
* The folders the life of an application uses, ready: `seed` for the data it starts with, `changes` for each change's history, and the black box tests, with a Playwright test of the page and an API test of the endpoint, each with its own data.
* `AGENTS.md`, the guide for the AI, saying how the application is laid out, how to add components, and the rules of each stage. The AI interface requires every AI to read it.

Front end packages are installed and run with pnpm, never npm.
See OfficeAssistant's [life of an application](https://github.com/officefloor/OfficeAssistant/blob/main/docs/lifecycle.md) for how it is used.

### Running locally

An application runs locally as it does on AWS, on AWS Emulator, so what the person tries is what goes live.
There is one way to run it, `LocalRun` in `officebuild_run`, and three ways in, so a developer with an IDE and OfficeAssistant with an AI work the same way, and an application can be handed to a team as it grows:

* `officebuild:run`, from Maven, as OfficeAssistant's `run` tool runs it, and a developer from a terminal.
* `LocalRunExtension`, a JUnit extension, running it for the black box tests on an emulator of their own, with their own seed data.
* `RunLocally`, a main class, running it from an IDE, with `-Dofficebuild.debug=<port>` to attach a debugger to the function.

Each build describes what to run, so the extension and an IDE never repeat the pom. Given the plugin's `components` and `application`, the `describe` goal also writes `target/officebuild/application.json`: the application's name, its components, the function's runtime class path and the application's folder, the nearest holding `seed` or `changes`. The function runs the classes the build or the IDE compiles into `target/classes`.

Each run, in fixed steps:

1. Ensures AWS Emulator is running, through OfficeCloud's `AwsEmulator`, as OfficeCloud's tests start it. It is kept running between runs, so a run starts quickly. It is the installed emulator, as in OfficeAssistant's image, otherwise the emulator in Docker. Either way only on loopback, with telemetry off. `officecloud.emulator.mode` chooses `installed` or `docker`. Trying an application uses port 9497, and the black box tests 9597, so testing never changes what is being tried.
2. Removes what the application deployed to it before, with the deployer's own removal, as on AWS. So each run starts from the seed data, as each test starts from its own.
3. Runs the key command, then deploys only what the function uses, through the deployer's `deployLocally`. Each part marks the resources it describes that are left out locally, the hosting, as OfficeCloud's definition holds them, so OfficeBuild holds no list of its own. A stack that is all hosting, such as those of `us-east-1`, is left out. What the hosting gives the function, its environment and its log group, becomes outputs of the local stack. Something kept needing what is left out fails, naming both. Then the work after deployment runs, with no answers. Should removing or deploying fail, other than by the seed data, the emulator is restarted clean and the application deployed once more, so nothing left by an earlier run decides what is tried.
4. Loads the seed data from `seed`, each part through its own `SeedType`.
5. Puts back the usage kept in `changes`, so the AI sees everything tried during the change.
6. Starts the function in a JVM of its own, as on Lambda, given its environment, the emulator's address and keys, and a trust store of the JDK's certificates with the emulator's added. A small runner, using only the JDK, takes each event over HTTP on loopback, so nothing is added to the application's class path. It opens the function at once, so a failure to start is seen at once. It ends when whatever started it ends, however that ends, as its input closes.
7. Serves it through OfficeCloud's `LocalFunctionUrl` on `https://localhost:8443`, with the front end's built files, sending to the function the paths the distribution would. The certificate, made for each run, is written beside it, so a browser can trust only it. Its timer calls the application's work on a schedule, from the manifest's `Schedules`, as the rules in AWS are not there locally: each minute at most, and never recorded as a person's request.

**Served as deployed.** Given `-Dofficebuild.served=<address>`, a run deploys nothing and loads no seed data. It serves what the deployer last deployed to the emulator, from the stack's own outputs, by `Deployer.serveDeployed`, at that address, with each component's stand ins. OfficeBootstrap's stand in for CodePipeline serves each release this way once deployed, as AWS Emulator has no hosting, so the end to end tests reach the live application. `-Dofficebuild.emulatorAddress` tells the deployer the address it is served at, as the origin the stack is given and the address `deployed` answers. Both are only for AWS Emulator.

Stopping it stops the function and leaves the emulator running, with what was deployed, so the next run starts quickly and a test can still look. Run again, the emulator's part takes about 2 seconds rather than about 9, so the build is most of what is left.

Each line the function writes goes to its log group in the emulator, as Lambda sends it. A usage line, one with `usage` as OfficeCloud's `UsageEndpoint` writes it, also goes to the usage file of the prompt being tried, `changes/<change>/<prompt>.usage.jsonl`, with that `change`, `prompt` and its `time` added. `-Dofficebuild.change` names the change being worked on, `-Dofficebuild.prompt` the prompt tried, and `-Dofficebuild.startedFrom` the prompt the change started from. The usage files of the change, and those two prompts, are put back at their own times.

Given `-Dofficebuild.requests=<file>`, each request the application answers is added to that file as one JSON line, by `RequestRecorder`: its `time`, `method`, its `path` as the API names it, such as `/api/orders/{id}` for `/api/orders/42`, its `status`, and the signed in `user` and their `groups`, left out when signed out. Never a body, a header's value or a password. A path not of the API is given as requested, without its query. The API's paths are read from `officefloor/rest` in the folders of the function's class path. The user is the one the request's session belongs to, looked up before the application answers, so a sign out is still recorded as who made it. The application describes where its sessions are, as OfficeCloud's `SessionLookups` in the manifest, and the module owning them looks them up through its `SessionLookupType`, found in the application's modules as a `SeedType` is. Sign in's reads its sessions table with its key, only reading, so looking never changes a session. So an attack on the application is proven made, not only reported. The MCP server started with `--requests <file>` gives it to each `run`, as OfficeAssistant does for its release run's security stage. See step 10 of Building it in OfficeAssistant's `docs/lifecycle.md`.

Given `--tests <folder>`, the MCP server writes how far the tests have got as they run, by `TestProgress`, for OfficeAssistant to show in the conversation. `tests.json` holds the run, its kind, `change`, or `before` as `check_before` runs the tests against the earlier code, its state, and the Java tests passed and failing, counted from Surefire's line for each test class, as their total is not known until they end. The black box tests are counted by a Playwright reporter of OfficeBuild's own, written into the folder and named in `PW_TEST_REPORTER`, which Playwright adds beside the reporters the tests configure. It reaches Playwright through Maven, Surefire, the template's `BlackBoxTest` and pnpm, so a project needs nothing of its own. It writes `blackbox.json`: the run, the tests to run, known from the start, and those passed, failing and skipped. They are counted together, whatever part of the application each tests, so nothing depends on where a test is written. `BlackBoxTest` itself is not counted as a Java test. Each file is written whole, then moved in place.

Each status is one line, `OFFICEBUILD_RUN` and its JSON: `running` with the `address` and `certificate`, or a failure with its `message`: `emulator_not_started`, `deploy_failed`, `seed_not_loaded`, `usage_not_restored` or `application_not_started`, then `application_stopped` if it stops by itself. A seed failure names the file, the entry and what is wrong, for the AI to correct. While running, `target/officebuild/run/run.json` gives the address, the log group, the emulator's port, and in `messages` the path listing the messages the application sent, only when one of its stand ins catches any. The extension and `RunLocally` name the same statuses when they fail to start.

The goal `officebuild:usage` asks the log group of the application's last run a Logs Insights query, `-Dofficebuild.query`, over `-Dofficebuild.days`, 30 by default. It works while the application is stopped, as the emulator keeps the log group until the next run, so the AI can ask while it changes the application. Its answer is one line, `OFFICEBUILD_USAGE` and its JSON: `answered` with its `rows`, or `not_run` or `query_failed`. Once live, it is to ask AWS.

The MCP server's tools `run`, `stop` and `usage` use them. `run` builds first, then starts `officebuild:run`, keeping it running, and answers once it gives its status, with `build_failed` if the build fails. Running again stops it first, and the server stops it when it stops itself. `stop` answers at once, even while a run is still building: that run then answers `stopped` and starts nothing. `build`, `check` and `deploy` stop it first, as building rewrites what it runs from, the back end's classes and the front end's built files. Until then it keeps running as the person left it, so the AI sees and works its window, and OfficeAssistant closes the window once it stops. Builds never overlap, so a run's build and the AI's own wait for each other.

The messages the application sends people, such as emails, are caught by OfficeCloud's stand ins, so nobody receives them. The run serves them together at `/.local/messages/` on the application's origin, with OfficeCloud's `LocalMessages`: a page for a developer, and `list.json` for Office Assistant. The tool `messages` lists them, newest first, without what they say, or gives one whole by its `id`. It answers a fixed status: `read`, `sends_none`, `unknown_message`, `not_running` or `failed`. They are of the run only.

### Attacking the application

While releasing, the tool `request` sends one request to the application `run` started, and nowhere else, so the AI can attack it as a person trying to break in would. It takes `method`, `path`, `headers`, `body` and `as`.

* **Only the application.** The path must start with `/`, so the address is always the one `run` gave. Only that run's certificate is trusted, and redirects are not followed, but for signing in, which follows those on the application's own address only. Headers the connection sets, such as `Host`, are refused.
* **Who sends it.** `as` is `signed_out`, or a seed user's name from `seed/users`. The tool signs that user in itself, with their password, through the sign in the application's parts describe, and keeps their cookies for their later requests. So the AI gets a session to attack the endpoints with by naming the user, and an incorrect password never stands in its way. This is only for making a session. The sign in itself, the part most attacked, the AI attacks as `signed_out`, and in the window, with the names and passwords in `seed/users`, which it reads as any file of the project. A user whose cookies the application ends, such as by signing out, is signed in afresh next time.
* **Where to sign in.** A part describes its sign in in the manifest's `SignIns`, each a path taking `{"username","password"}` and setting the session as a cookie. OfficeCloud's `CognitoHttpSecurity.addLoginEndpoints` describes `<base>/login`. Run locally with a provider such as Google, OfficeCloud's stand in for it describes its own, which checks the seed user's password, then sends on through the application's own sign in with the provider, back to the stand in, which signs that user in at once, as choosing them on its page does. The tool follows those redirects, keeping the cookies each sets. So an application signing in only through providers is attacked as each seed user too. `officebuild_run` writes the paths into `run.json`, beside the certificate.
* **The body's hash.** A body is sent with its SHA 256 in `x-amz-content-sha256`, as the application's address needs, unless the AI gives that header itself to attack it. A `DELETE` with a body is refused before it reaches the endpoint, as on AWS, so the tool tells the AI to attack a `DELETE` without one, as that `403` says nothing of the endpoint.
* **What it answers.** A fixed status: `answered` with the answer's `code`, `headers` and `body`, the body cut at 64 KiB, and the values of cookies it sets shown only as kept. Or `not_running`, `not_allowed`, `unknown_user`, `no_sign_in`, `not_signed_in` or `failed`, with a message.
* **Recorded.** Each request the application answers is recorded as any other, with who made it, so what the attack did is seen after.

Sessions end when the application stops, as its seed data loads afresh when it starts again.

`check` answers a fixed status too: `checked` when everything built and every test passed, with `coverage` when given `since`, as in Coverage, `quality_failed` when they passed but the quality of the code did not, as in Code quality, or `check_failed` with a message saying what failed. So OfficeAssistant's release run judges each stage from the status, never from the message.

Given `before`, a commit, `check` runs the tests as they are now against that commit's code instead, so shows whether they test what changed since. It makes a Git worktree of the commit in a folder of its own, puts `tests` in it as the project has them, committed or not, leaving out what Git ignores, and starts the components' MCP servers there. The back end is verified, never installed, so what is installed stays the project's own. The worktree is removed after. `checked` means every test passed there, so the tests test none of the change. `check_failed` means one failed, where the black box tests stop when their progress is reported, as one failing is enough, and each of the rest may wait its whole time for what is not there yet. `not_checked` means that code could not be made, such as a commit not found or a component's server not starting. OfficeAssistant's tests stage fails as `not_testing_change` on `checked`, and as `not_checked` on `not_checked`, each a try. See step 10 of Building it in OfficeAssistant's `docs/lifecycle.md`.

### Code quality

`officebuild_quality` checks the quality of an application's code, with rules held there, never in the application, so the code checked can not change them. They change only with a release of OfficeBuild.

* **The back end** is checked with PMD, `JavaQuality`, by the rules in `pmd.xml`. Each finds a likely fault, or code too complex to follow, never a matter of taste, so no try is spent on style. A violation turned off with `@SuppressWarnings` or `NOPMD` is itself a problem, `Suppressed`.
* **The front end** is formatted with Prettier, then checked with ESLint, typescript-eslint and the rules of React hooks, by `web/quality.js`, a package of its own with its lock file. Comments turning a rule off are ignored, and `@ts-` comments are problems. Code made by tools, such as `routeTree.gen.ts`, is left alone. `WebQuality` installs the package once with pnpm, under `~/.officebuild/quality/web`, in a folder named by what it holds. Where it is already installed, `OFFICEBUILD_QUALITY_WEB` names its folder, as OfficeAssistant's image does, so nothing is fetched while checking.
* **The database's migrations,** in `src/main/resources/db/migration`, are checked to hold only what Aurora DSQL accepts, by `web/migrations.js` with AWS's `dsql-lint`, MIT-0, at a fixed version in the same package, so the image has it too. The PostgreSQL standing in for DSQL locally accepts more, so this finds on this computer what DSQL would refuse when deploying, such as a column added with a default, a type changed, or an index made without `ASYNC`. Flyway runs each migration as one transaction, so each is given to `dsql-lint` inside `BEGIN` and `COMMIT`, on its first and last line, and a migration with more than one change to the schema, or one with data, is refused too. So each migration is one change, applied whole or not at all, with one version and one checksum in Flyway's history, which is how DSQL applies it. OfficeBuild's own rules keep it so: a migration may not start or end a transaction itself, `officebuild/migration_transaction`, have Flyway settings of its own in a `.sql.conf` file, which could run it outside a transaction, `officebuild/migration_settings`, or be any kind but a versioned one, `V<number>__<what>.sql`, `officebuild/migration_kind`, as a repeatable one runs again whenever it changes. A migration of only changes to data may hold several, as DSQL applies them whole. Each problem's rule is `dsql-lint/` and the rule `dsql-lint` names, and its message says what to write instead.

`officebuild:quality` checks a module: its Java, its front end when it holds a `package.json`, and its migrations when it holds `src/main/resources/db/migration`. It has no settings and can not be skipped. Each problem is an `[ERROR]` line, with its file, line and rule, and any fails the build. So a developer checks as OfficeAssistant does.

`check` runs it once every test passes, answering `quality_failed` with the problems. Given `quality` false, it leaves it out, as OfficeAssistant's tests stage does, the prototype's code being made clean only in the next stage. `build` never runs it, and while prototyping runs no tests either, so prototyping stays quick. Java formatting is left out, as no formatter for the tab style has an Apache licence.

### Security tools

With the quality, `check` runs the security tools that are not AI, answering `security`: `scanned` with its `findings`, or `not_scanned`. Each finding gives its source, rule, file, line, severity, `critical`, `high`, `medium` or `low`, and a plain message, never the secret itself. It never fails the check: which severities must be fixed is decided by what checks, such as OfficeAssistant's release.

* **Secrets.** `SecretScan` looks through every file Git keeps or would keep for private keys and the keys and tokens of AWS, GitHub, Stripe, Slack, Anthropic and Google, each `critical` or `high`, and for a value named like a secret, `medium`, as it may well be none. The seed data and the tests' copy of it are left out, as they are never deployed.
* **Static security rules** are part of the quality's rules, so a breach fails as `quality_failed`: PMD's security rules for the back end, and for the front end no code built from text, no `javascript:` address, and no HTML set from what a person enters, as React escapes all else.

`officebuild:security` runs them, writing one line, `OFFICEBUILD_SECURITY` and its JSON.

### Coverage

Given `since`, a commit, `check` measures how much of the change the tests run: of the lines holding code that were added or changed since then, how many the tests ran, for the back end and the front end each. It answers `coverage`, `measured` with `backEnd` and `frontEnd`, each with its `lines` and those `covered`, or `not_measured`. It is only recorded, never failing the check.

* **What is measured** is named by the environment variable `OFFICEBUILD_COVERAGE`, a folder, which `check` sets for the run of the tests, emptied first. Without it nothing is measured.
* **The back end** runs with JaCoCo's agent in the function's JVM, from `officebuild_run`'s `Coverage`, which writes `backend.exec`. JaCoCo is EPL 2.0, used only while testing, and Maven downloads it as any dependency. `BackEndCoverage` reads it against the built classes.
* **The front end** is measured by Chromium around each page, through the template's Playwright fixture, `tests/fixtures.ts`, which writes `frontend-*.json`. Vite writes source maps only when measuring, so `web/coverage.js` leads what ran back to the lines of the front end's own code. A line the source maps lead to holds code, so comments and blank lines are not counted. Code no test loaded counts as not run. Code Vite leaves out of the build is not counted.
* **The lines changed** are found by `ChangedLines` with Git: changed since the commit, committed or not, and every line of a file Git does not yet know.

`officebuild:coverage -Dofficebuild.since=<commit>` works out the figures from what the tests measured, writing one line, `OFFICEBUILD_COVERAGE` and its JSON, as `officebuild:usage` does.

Not yet: only one function runs locally; storage's addresses for the browser, served through `LocalFunctionUrl`'s `/.local/s3/`; and asking AWS once live.

### The code's repository

Going live keeps the application's code in the person's own AWS account, in a CodeCommit repository named as the application. No stack holds it, so removing, upgrading or failing to make a stack never touches the code. `Deployer.ensureRepository` makes it when it is not in the account, before the operations stack, whose pipeline runs from it, so the code is made first and always kept, and the pipeline may be made again at any time. Removing the application never removes its code. Decided on 14 December 2026, step 14.9 of Building it in OfficeAssistant's `docs/lifecycle.md`, as a repository deleted outside its stack could not be made again by updating it.

`officebuild:push` pushes a branch, `main` unless `officebuild.branch` says otherwise. A push starts nothing. Given `-Dofficebuild.delete`, it deletes the branch in place of pushing it, such as the release branch once released. Given `-Dofficebuild.force`, the branch replaces the repository's, as for a prototype's branch, which only one computer works on and going back rewrites. Given `-Dofficebuild.lease`, a commit, or `none` for a branch that must not be there, the push or delete is made only while the repository's branch is still that, else it is `rejected`, as for the release branch, the lock, so two computers never replace each other's without knowing. Git checks it with `--force-with-lease`. It answers one line, `OFFICEBUILD_PUSH` and its JSON: `pushed`, `deleted`, also when the branch was not there, or `gone` when CodeCommit answers there is no repository of the application's name, `not_connected` when there is no AWS sign in, `rejected` when the repository has changes the branch has not, or `failed`, with its `message`. Only CodeCommit's own answer that the repository does not exist is `gone`. Being refused, as when a role is denied, is `failed`, so a fault of access is never taken as the code being gone. AWS Emulator does not enforce IAM, so that is proven only in a real account. CodeCommit makes the first branch pushed to a new repository its default, and never deletes its default, so `main` is pushed before any other branch.

`officebuild:fetch` takes a branch as kept there into `refs/remotes/codecommit/<branch>`, so OfficeAssistant takes in an upgrade, or the person's work on another computer, before a change. It answers `OFFICEBUILD_FETCH`: `fetched`, or `not_found` when the branch is not kept, or the failures of `push`, `gone` included. OfficeBuild can not tell a repository never made from one deleted: OfficeAssistant tells them apart by `pipeline.json` on `main`.

`officebuild:deployed` reads what is deployed: `OFFICEBUILD_DEPLOYED` with `deployed`, its `address`, and the names of the asks with no answer yet, such as the first administrator, or `not_deployed`. Given `-Dofficebuild.asks=false` it reads no asks, needing only the narrow role.

`officebuild:history` reads the migrations applied to the database that is live, only reading, with the person's full sign in: `OFFICEBUILD_HISTORY` with `read` and `applied`, each with its `version`, `script` and `checksum`, or `not_deployed`.

`officebuild:schema` checks the migrations of `-Dofficebuild.releaseMigrations` can be applied while the code that is live keeps running, run on a worktree of the commit that went live, with the level in `-Dofficebuild.history`. It walks the path on its own local PostgreSQL, on port 5697, checking the live code passes `validate` after each migration, then compares the tables with those made from empty. It answers `OFFICEBUILD_SCHEMA` with `checked`, or a status such as `schema_cleaned_too_soon` with a message naming the migration. `OfficeBuildTools.checkSchema` runs it for OfficeAssistant.

**The MCP tool `live_migrations`** tells the AI which migrations are applied to the database that is live, so it never changes one and never reads files to know. It never asks AWS. While releasing it reads the file OfficeAssistant keeps as it reads the history from AWS at the release's start, given with `--history FILE`, and while prototyping `live.json` on `main`, which OfficeAssistant writes as a release goes live. It answers `live`, naming each migration's `version` and `script`, `no_database`, or `not_read`, with its `source`, `live_database` or `main`. Added on 18 December 2026, in step 16.9 of OfficeAssistant's `docs/lifecycle.md`.

`CodePush` signs the push from Java as AWS's `git-remote-codecommit` does, so no AWS command line is needed. The user name is the access key, with the session token after a `%`. The password is the time, `Z`, then a Signature Version 4 signature of `GIT` on the repository's path, for `codecommit`. Git is given them by a credential helper reading its environment, so they are never on a command line, nor written down. AWS Emulator serves CodeCommit and its Git, so the tests make the repository, push, fetch, delete a branch, are refused a push that would lose changes, keep the repository once the operations stack is deleted, and make it again once it is deleted. The emulator checks only the access key, so the signature is checked against one worked out apart, as botocore signs. A push to real CodeCommit proves it.

The emulator serves CodeCommit's Git over HTTPS with its own certificate. `AwsAccess.getCertificate` names it, and Git trusts it for the push alone.

`deploy`, `push`, `user` and `destroy` reach AWS Emulator in place of AWS when given `-Dofficebuild.emulatorPort`, starting it if need be, so going live is tried end to end with no AWS account, as OfficeBootstrap's build test does. The emulator has no hosting: its CloudFormation has no `FunctionUrl` of a function URL, nor CloudFront, WAF or pricing plans. So deploying to it leaves the hosting out, as running locally does, and the application gets no address. Everything else is deployed as on AWS, so sign in, its users and the first administrator are real. Code larger than 8 MB is uploaded in parts, as S3 recommends, since the emulator takes less than 20 MB at once.

**What a component keeps stays when the component is taken away.** A resource marked kept in its template, its `Metadata` naming `OfficeCloud::Kept`, such as OfficeCloud's user pool with its people, is carried forward by `Deployer` from the stack as deployed whenever a later template lacks it, in `KeptResources`, and the progress says `Keeping <resource> of <stack>`. It stays under the same logical id, as it was last deployed, so adding the component again finds it as it was, and nothing is imported, which AWS Emulator cannot do for a user pool. It may refer only to what is still in the stack, else deploying fails, naming what it needs. Only `destroy` deletes it, with its stack.

`deploy` given `-Dofficebuild.deployRole=<ARN>` passes that role with each change set, so CloudFormation makes the application's resources with the role's rights, and the caller needs only to pass it. The release pipeline's build deploys this way, so its own role stays narrow: change sets, the code's upload, SSM parameters, and the calls of the work after deployment, which runs with the caller's rights. A stack keeps the role it was made with, so removing it uses that role too. Without it, CloudFormation uses the caller's own rights, as when a developer deploys. See The release pipeline in OfficeAssistant's `docs/lifecycle.md`.

Deploying writes what the work after deployment asked but got no answer into `deployed.json`, as `Unanswered`, and `OfficeBuildTools.deploy` gives it back as `unanswered`. OfficeCloud's sign in asks for `administrator.password` only while the application has no administrator, so OfficeAssistant asks the person for one once live, and `OfficeBuildTools.addUser` adds them with the password the person typed, reaching Maven only through its environment.

`Project.setRegion` sets the application's `<region>`, as the person chooses at the first release, adding it after the application's name if not there.

### The parts in `us-east-1`

CloudFront takes its firewall, and the certificate of the application's own domain, only from `us-east-1`. Its plan is managed there too. `deploy` makes these by calling each service, in `EdgeParts`, not through CloudFormation. Decided on 2 January 2027.

**Why.** An account from AWS's new sign up is a member of an organisation whose service control policy refuses CloudFormation in `us-east-1`, so a person's first deploy would fail. The person can only change that policy by activating AWS's advanced features, which can not be undone. The same policy, which AWS publishes, allows WAF, Certificate Manager, CloudFront and its plan there.

* **What to make is still described once, by OfficeCloud,** in the templates of the stacks `EdgeFirst` and `EdgeLast`. `EdgeParts` reads those, and gives the same outputs the stacks would. A kind of resource it does not know fails the deploy.
* **An application with a stack there already keeps its stacks,** so nothing of a live application is made again.
* **The alarm on requests and its topic are left out,** as the policy refuses both. Nothing takes its alerts yet, and AWS emails the account at 50%, 80% and 100% of the plan. Decide how the owner is told of growth before adding one.
* **The firewall** is named `<application>-edgefirst`, as its stack would name it, and changed only when its rules differ.
* **The certificate** is tagged `officebuild:application`, so one the person made is never used or removed. The record showing the domain is theirs is left in the hosted zone when the certificate is removed, as another certificate of the same domain uses the same record.
* **The plan** is waited for, and a plan the person pays for is never changed or ended by a deploy. A free plan ends at once. A paid one ends with the month, and its distribution can not be removed until then, which `destroy` says.
* **`destroy`** ends the plan before removing the distribution's stack, then removes the firewall and certificate. The parts are of the kinds `plan`, `firewall` and `certificate`.

Tried by hand on 2 January 2027 in an account under that policy: the firewall and plan were made, changed and removed. Still to prove on AWS: `EdgeParts` itself, a certificate, and the release pipeline's build doing the same with its own rights.

**Secrets a stack makes up.** A parameter listed in the manifest's `GeneratedParameters`, such as the key of CloudFront's doors, is given 32 random bytes the first time, then keeps its value, so it is never read back, saved elsewhere or logged. Left out when run locally, as there is no CloudFront.

### The operations stack

Designed on 11 December 2026, for step 14.3 of Building it in OfficeAssistant's `docs/lifecycle.md`, after trying the pipeline and its narrow roles in a real account in step 14.2. See The release pipeline there for why.

Each application has a stack that runs it, `<application>-operations`, beside the application's own stacks. It is made at the first going live, with the person's full sign in, and upgraded when OfficeBuild's is newer. Only `destroy` removes it, as it takes the whole application down. It runs from the code's repository, made before it and never held by it, so the stack holds no state that can not be made again. It holds:

| Resource | Why |
| --- | --- |
| The pipeline | CodePipeline V2, queued: Source from `release`, Check version, then Deploy. Nothing starts it on a push, so each stage of a release is kept on `release` without being deployed. OfficeAssistant starts each run, naming the commit |
| The artifacts' bucket and the builds' log group | What the pipeline passes between actions, kept 3 days, and the builds' logs, kept 30 days |
| Check version | A CodeBuild project on AWS's own image, keeping the deploy project's image matching `officebuild-version` |
| Deploy | A CodeBuild project running `officebuild:deploy` from the build image of the application's `officebuild-version` |
| The boundary | A managed policy, `<application>-boundary`, the most any role the application's stacks make may do |
| The roles | Check version's, the build's, the deploy role, the pipeline's, and the narrow role |

Its outputs are `Version`, the operations stack's own version, a whole number OfficeBuild raises as it changes the stack, the pipeline's name, and the ARNs of the deploy role, the boundary and the narrow role.

**The roles.** Each may do only what it was found to need in step 14.2:

* **Check version** may pull the repository, read the pipeline's artifacts, describe the build images, read and update the deploy project alone, and write its log.
* **The build** may pull the repository and the build image, write its log, and change only the application's stacks, here and in `us-east-1`: reading what is deployed, with `GetTemplate`, and `CreateChangeSet` and `DeleteStack` only when `cloudformation:RoleArn` names the deploy role, so it can never change a stack with its own rights. It may pass the deploy role to CloudFormation alone, upload to the application's buckets, read and write secrets under `/officecloud/`, list and delete them only under the application's own `/officecloud/<application>/`, and make the calls of the work after deployment: five Cognito calls on the account's user pools, the storage bucket's CORS, SES's identities, and connecting to the account's DSQL clusters as their admin, `dsql:DbConnectAdmin`, to apply the database's migrations. AWS names the clusters, so the application can not. It makes the parts in `us-east-1` with its own rights: the application's firewall by name, certificates only with the application's tag, adding only the CNAME records whose names start with `_`, and CloudFront's plan, never approving one that is paid for. It may never touch the operations stack.
* **The deploy role**, which CloudFormation takes, may use the services OfficeCloud's components make, named by the application where AWS allows: roles, functions, log groups, buckets, tables and the schedules keeping functions' snapshots beginning with the application's name. Cognito, CloudFront, WAF, SES, DSQL, SNS, CloudWatch alarms and the pricing plan are named by AWS, so are not. It may make a role, or change one's policies, only when the role carries the boundary, and may never remove a boundary. It may never touch the operations stack, its roles or the repository, and may never make an IAM user or access key.
* **The boundary** allows what the application's functions do: their own logs, invoking functions, the application's tables and buckets, secrets under `/officecloud/`, Cognito, SES sending and DSQL connecting. It allows nothing of IAM. So bad code reaching `main` can make only a function that does what an application's function may.
* **The pipeline's** may read the repository and the artifacts, and start and follow the two builds.
* **The narrow role** trusts the account, so the person's full sign in may take it, for an hour at most. It may push to and pull from the repository, read the operations stack and the application's stacks, start the pipeline's runs, and follow them and their builds. OfficeAssistant reads costs with the person's own sign in, so it needs no right to. Step 22 adds changing the day and hour of upgrades.

**Every role of the application carries the boundary.** `deploy` given `-Dofficebuild.permissionsBoundary=<ARN>` sets `PermissionsBoundary` on every `AWS::IAM::Role` of the application's stacks before deploying them, so a role any component makes carries it, with nothing asked of OfficeCloud. The pipeline's build passes it beside the deploy role. A developer deploying from their own computer passes neither, as before.

**Every bucket and role has the application's whole name.** The roles may touch only what begins with it. CloudFormation cuts a stack's name to fit a bucket's 63 characters, or a role's 64, so `deploy` names those it would cut, in `Deployer.withFullNames`: the application's name, the start of the logical id, and 12 random characters. One already deployed keeps its name, as another would replace it. Found on 28 December 2026, as a real application of 40 characters, the longest allowed, was refused its first bucket.

**The code is never lost.** No stack holds the repository, so removing the operations stack, or rolling it back as it failed to be made, leaves the code as it is. Setting up makes the repository again only when CodeCommit says it is not there, such as when the person deleted it, so the code on this computer is pushed to it again. The push asks CodeCommit for the repository's address.

**Looking into a problem, read only.** `officebuild:investigate`, with the person's full sign in, makes the role `officebuild-investigate`, one in each account, or brings it up to date. It has AWS's `ReadOnlyAccess`, and is denied the application's data, its people and secrets: S3 objects, DynamoDB items, DSQL connections, SSM and Secrets Manager values, KMS decrypting, and Cognito's users. It is taken from the person's sign in, for an hour at most. It answers one line, `OFFICEBUILD_INVESTIGATE`, with the status `ready` and the `role`'s ARN, else `not_connected` or `failed`. OfficeAssistant uses it to sign its AI in to the AWS console, read only, when the operations stack can not be set up.

**The person's administrator, from a root sign in.** No role may be taken while signed in as an account's root user, so `officebuild:administrator`, with the root sign in, makes the person an IAM user with AWS's `AdministratorAccess` and a password to sign in to the console, tagged `officebuild:made-by`. The user name and password are given in the environment, `OFFICEBUILD_ADMINISTRATOR_USERNAME` and `OFFICEBUILD_ADMINISTRATOR_PASSWORD`, so the password is never on a command line, and it is never logged. It answers one line, `OFFICEBUILD_ADMINISTRATOR`, with the status `made`, with the `account` and its console's `signIn` address, `exists` when a user of that name is in the account, which is never changed, `weak_password` when the account's password policy refuses it, `invalid_name` when IAM does not allow the name, else `not_connected` or `failed`. Only `made` leaves anything made: a user part made is removed. OfficeAssistant uses it once, then the person connects again as that user. Only an account from AWS's advanced sign up, or an older one, has a root user.

**The image is kept matching.** CodeBuild takes a project's image from its settings as a build starts, so Check version sets the deploy project's image to that of the `officebuild-version` about to be deployed, by its digest, answering `image_set`, `image_matches` or `image_not_found`, which stops the run before anything is deployed. The operations stack names the deploy project's image as a parameter. Upgrading the stack passes the project's current image back, so an upgrade never sets it back. Build images are in Amazon ECR Public, `public.ecr.aws/officefloor/officebuild`, tagged with the platform's version. The stack takes the images' repository as a parameter. ECR Public holds only published versions, so a SNAPSHOT takes its image from the repository `officebuild` in the account's own ECR, in the application's region, which `build-image/push.sh <region>` makes and pushes to, until step 21 publishes them. Each push expires the images it leaves untagged.

**Taking an application down,** to release it again from a clean start, is the goal `officebuild:destroy -Dofficebuild.application=<application> -Dofficebuild.region=<region>`, in `TakeDown`. It finds the application's stacks by name, so it works whether the application was released through its pipeline or deployed from this computer. It removes them in the order they depend on each other, as a role of its own, `cleanup-<application>`, as the roles a stack was deployed with may be gone, emptying their buckets and turning off the database's deletion protection first. Then it removes what they leave: buckets, tables, log groups and roles named after the application, and the secrets a deployment from this computer declared. It never removes those of another application whose name starts with this one's, such as `shop-admin` beside `shop`, found by its stacks. The code's repository is kept unless given `-Dofficebuild.deleteRepository=true`.

Only a person runs it, never the AI: it is not a tool of the MCP server. It removes nothing unless given `-Dofficebuild.confirm=<application>`. Without it, it lists all it would remove, with a severe warning that this is for good, and that it is best effort: it finds only what OfficeBuild makes, by the names it gives them now, so what was changed or added by hand, or named another way by an older version, may be left and keep costing money, and the person must check AWS themselves. The warning is given again once removed. Its answer is one line, `OFFICEBUILD_DESTROY` and its JSON, with a `status` of `removed`, `confirm_needed`, `nothing_found`, `not_connected`, `stack_not_removed`, `partly_removed` or `failed`, what was `found`, and what was `left` with AWS's own `reason`, so a failure can be given to the person's AI to explain. A menu item in OfficeAssistant may later run it for the person. A distribution on a paid flat-rate plan can only be removed once the plan ends, at the end of the month.

**Reading it, with fixed statuses.** `officebuild:operations` answers one line, `OFFICEBUILD_OPERATIONS` and its JSON: the `status`, `none` when there is no stack, `current`, `older`, to upgrade, or `newer`, made by a newer OfficeBuild, which is never changed, and the pipeline's latest `run`, `none`, `running`, `succeeded`, `image_not_found`, `deploy_failed` or `failed`, never AWS's text. While deploying, `parts_made` and `parts_of` say how many of the application's parts AWS has made, from the deploy's log, all the stacks begun together. `image_not_found` is read from the line Check version writes in its log. Given `-Dofficebuild.setUp`, it makes the repository when it is not there, adding `repository` `made`, then makes or upgrades the stack with the person's full rights, adding `set_up`, `made`, `upgraded` or `unchanged`. Given `-Dofficebuild.commit`, it reads the run of that commit in place of the latest, as the newest of the pipeline's last 20 runs whose source was that commit, adding the `action` under way, `CheckVersion` or `Deploy`. Given `-Dofficebuild.startRun`, it first starts a run of that commit, or of `release` as it is when no commit is given, adding `started`, which the narrow role may do. Nothing else starts a run. `-Dofficebuild.pipelineEndpoint` sends CodePipeline's calls elsewhere, as OfficeBootstrap's build test sends them to its stand in. Once made, it answers the stack's `version`, the `application` and `region` where the code and pipeline are, which OfficeAssistant keeps in `pipeline.json`, and the `narrow_role`'s ARN, for an AWS profile that takes it.

AWS Emulator, tried on 11 December 2026, makes every resource the stack holds, keeps a role's boundary, and runs a pipeline started by hand, through CodeBuild. But its CodeBuild runs the commands in a bare environment of its own, not the image named, and a branch moving does not start the pipeline. So `OperationsTest` makes the stack on the emulator, reads it and pushes to it. OfficeBootstrap's build test stands in for CodePipeline, running the deploy project's commands in the build image against the emulator, and the pipeline itself is proven in a real account.

**The build image** is built by `build-image/build.sh`, from `build-image/Dockerfile`, with the same fixed versions as OfficeAssistant's image, tagged `public.ecr.aws/u7x5u0t4/officebuild:<platform version>`. It fills Maven's repository and pnpm's store by building the template's application at that version, so it holds what the platform names, about 1 GB. A deploy fetches only what an application adds, preferring what the image holds. For a SNAPSHOT, it takes the parts built on this computer from the local Maven repository, or `OFFICEBUILD_M2`, with the version of OfficeFloor OfficeCloud names, and the local registry. `build-local.sh` builds it, for OfficeBootstrap's build test.

**Publishing the build image.** The release job, `.github/workflows/release.yml`, builds it once Maven Central has the version, taking everything from Maven Central and npm as people's applications do, and publishes it with `build-image/publish.sh`. A version already published is never replaced. It signs in to AWS as itself, so no key is stored, taking a role that only OfficeBuild's `main` branch can take, and which can only push this image. The release stops before anything goes out when the variable `BUILD_IMAGE_ROLE` is not set, as no application could go live on a platform without its image. Written on 28 December 2026, and first run in step 21.

Made once by hand, before the first release, in the AWS account to publish from:

1. Make the repository, in `us-east-1`, as ECR Public is only there: `aws ecr-public create-repository --region us-east-1 --repository-name officebuild`. Then make the role, in the account's own region: `aws cloudformation deploy --region <region> --stack-name officebuild-publisher --template-file build-image/publisher.yaml --capabilities CAPABILITY_IAM`. Give `--parameter-overrides GitHubProvider=<arn>` when the account already has GitHub's identity provider. They are apart as an account from AWS's new sign up is refused CloudFormation in `us-east-1` by its organisation's policy, found on 28 December 2026, though it may read ECR Public there.
2. In the console, under Amazon ECR, Registries, Public, Edit, ask for the custom alias `officefloor`. AWS approves it, and does not say how long that takes. It was asked for on 28 December 2026. Until then the image is named by the registry's default alias, `u7x5u0t4`, decided on 29 December 2026 so the release does not wait. Both aliases serve the same repository, and the default one stays, so once `officefloor` is active a later version can name it, and versions already released still find their image.
3. Set the variable `BUILD_IMAGE_ROLE` of the GitHub repository to the stack's output `Role`: `gh variable set BUILD_IMAGE_ROLE -R officefloor/OfficeBuild --body <arn>`.

### Running costs

Built on 15 December 2026, for step 15 of Building it in OfficeAssistant's `docs/lifecycle.md`, as its Running costs says. The part for any other account was built on 25 December 2026, and tried with stand ins only.

`officebuild:costs` reads the account's costs and keeps them in a file, `-Dofficebuild.costsFile`, `~/.officebuild/costs.json` by default, written whole so a reader never sees half. The costs are the whole account's, so it needs no project. It answers one line, `OFFICEBUILD_COSTS` and its JSON: `billing_page`, with the `address` of AWS's Billing page, `read`, `no_budget` or `not_read`. Failing, `not_connected` or `failed`, and nothing is kept.

**An account from the new sign up** keeps its costs on AWS's Billing page, `https://settings.aws.com/billing`, above the account, where nothing inside it may read them. Its person signs in as `AccountFullAccessRole`, which `Costs.isNewSignUp` knows from who signed in, asked of STS, which needs no rights and costs nothing. So the goal is run with the full sign in, as a narrow role taken from it hides who signed in. Where who signed in is already known, as OfficeAssistant knows it from AWS's sign in, `Costs.of` works the costs out with no call to AWS, and `Costs.keep` keeps them as the goal does.

**Any other account** has its costs read from an AWS Budget named `OfficeAssistant`, by `AccountBudget`, which costs nothing. `read` gives, in US dollars, the `budget`, what was `spent` since the first of the `month`, in UTC, AWS's `forecast` for it, and the `months` before. AWS takes hours to work these out once the Budget is made, so what it has not is left out. From the Free Tier API, where AWS answers: the account's `plan`, any `credits` left, and each of the `allowances` in use, `near` once 85% of it is used or forecast. With no such Budget, `no_budget`.

`-Dofficebuild.budget=10 -Dofficebuild.budgetEmail=you@example.com` sets the Budget first. It answers `not_an_amount`, `not_an_email`, as the email is needed to make it, or `failed` when AWS refuses. Changing only the amount keeps where it emails. It emails at 80% spent, and once AWS forecasts the month will pass it. At $0 it is a Budget of $1 emailing at the first cent. It starts 11 months back, so its history is seen from the first day. A Budget of any other name is left alone. Then AWS's Cost Anomaly Detection emails each day of unusual spending of $1 or more. AWS allows an account one monitor of its services, so one already there is used. The Budget is set even should this be refused.

**The MCP tool `costs`** reads only the file, given with `--costs FILE`, so the AI never asks AWS and can cause no charge. It is offered even with `--without-aws`. It answers the kept `billing_page`, saying to send the person to the page and never guess a cost, `read` or `no_budget` with what is kept, without the account's number, or `not_read` when nothing is kept, or what is kept is unreadable or not read.

Tried on 15 December 2026 in two real accounts from the new sign up: both answered `billing_page`.

### Open questions

* Whether the goal to create an application from the template is also offered without a project, as `mvn net.officefloor.build:officebuild-maven-plugin:create`, for developers.
* Whether the description format is owned by OfficeCloud, beside the module contract, or by OfficeFloor, so components that are not cloud capabilities can describe themselves too.
