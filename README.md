# OfficeBuild

Tools to build, try locally and deploy applications made from [OfficeFloor](https://framework.officefloor.net), [OfficeCloud](https://github.com/officefloor/OfficeCloud) and the other Office components.

Each OfficeCloud component describes the infrastructure it needs while it builds. OfficeBuild puts those descriptions together and deploys the application into your own AWS account.
Any OfficeFloor developer can use it on its own. [OfficeAssistant](https://github.com/officefloor/OfficeAssistant) contains it in its image for people who are not technical.

OfficeBuild provides the MCP server, `officebuild_mcp`, and the command line tools. OfficeAssistant contains them in its image and provides the web interface, typed and voice prompts, and the AI's feedback. OfficeAssistant has no MCP server of its own.

OfficeAssistant starts `officebuild_mcp` over HTTP on port 7879, on the Docker network only, where its AI container reaches it. For development it also runs over standard input and output.

The tutorials are at [build.officefloor.net](https://build.officefloor.net), for developers and their AI: making an application, adding to it, deploying it, and giving an AI the MCP server. They are in `site/`, `tutorials/test.sh` follows them so they stay true, and the Site workflow publishes them, before each release and after it.

## Why

AI is taking over much of the work junior developers once learned on, so fewer of them get the chance to gain experience.
AI also brings down what custom software costs to build.
OfficeAssistant aims to make custom software affordable for small businesses, a market that could rarely pay for it before.
A bigger market means more work where junior developers can help small businesses with their IT, and gain experience doing it.

## Modules

| Module | Holds |
| --- | --- |
| `officebuild_maven_plugin` | Artifact `officebuild-maven-plugin`. Goals `officebuild:describe`, which writes a component's definition while it builds, running OfficeCloud's describe; `officebuild:assemble`, the key command, which puts an application together from its components' definitions and writes the stacks to `target/officebuild/<environment>`; `officebuild:deploy`; `officebuild:destroy`; `officebuild:user`; `officebuild:run`, which runs the application locally on AWS Emulator; `officebuild:usage`, which asks what was done in it; `officebuild:quality`, which checks the quality of the code; `officebuild:coverage`, which works out how much of a change the tests ran; and `officebuild:security`, which runs the security tools, looking for secrets left in the code |
| `officebuild_run` | Runs an application locally on AWS Emulator, kept running between runs, as on AWS. The one way for `officebuild:run`, the black box tests' JUnit extension `LocalRunExtension`, and `RunLocally` from an IDE |
| `officebuild_deployer` | Deploys what the key command wrote into an AWS account, through CloudFormation change sets, and removes it again. Java API `Deployer` |
| `officebuild_quality` | Checks the quality of an application's code with rules held here: PMD for the back end, Prettier then ESLint for the front end, and `dsql-lint` for the database's migrations. Works out how much of a change the tests ran, with JaCoCo for the back end and Chromium's own measure for the front end. Looks for secrets left in the code. The one way for `officebuild:quality`, `officebuild:coverage`, `officebuild:security` and `check` |
| `officebuild_mcp` | An MCP server any AI agent can use to build, deploy, remove and add users, with passwords typed by the person on a page of its own, never through the AI. It coordinates each component's own MCP server |

An application imports the platform BOM, which names the versions of the components it is made from, and uses this one plugin, at the same version:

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
		<!-- Describes this component's infrastructure while building, puts the application together, and deploys it -->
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
			<configuration>
				<components>
					<component>.</component>
					<component>../web</component>
				</components>
				<application>my-application</application>
				<region>ap-southeast-2</region>
			</configuration>
		</plugin>
	</plugins>
</build>
```

`officebuild:describe` runs OfficeCloud's `officecloud:describe` at the platform's OfficeCloud version, so the application names no OfficeCloud version of its own.

Then `mvn officebuild:deploy -Dofficebuild.profile=<your AWS profile>`.

## Building

Needs Java 17 or later, Maven 3.9, and Docker, for the tests against AWS Emulator.
OfficeCloud is not yet published, so install it first, then OfficeBuild:

```bash
mvn -f ~/OfficeCloud/bom/pom.xml install
mvn -f bom/pom.xml install
```

[OfficeCloudCheck](https://github.com/officefloor/OfficeCloudCheck) is the end to end check of both.

## Licence

Apache 2.0. See [LICENSE.txt](LICENSE.txt).
