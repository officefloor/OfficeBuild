# OfficeBuild

Tools to build, try locally and deploy applications made from [OfficeFloor](https://officefloor.net), [OfficeCloud](https://github.com/officefloor/OfficeCloud) and the other Office components.

Each OfficeCloud component describes the infrastructure it needs while it builds. OfficeBuild puts those descriptions together and deploys the application into your own AWS account.
Any OfficeFloor developer can use it on its own. [OfficeAssistant](https://github.com/officefloor/OfficeAssistant) contains it in its image for people who are not technical.

OfficeBuild provides the MCP server, `officebuild_mcp`, and the command line tools. OfficeAssistant contains them in its image and provides the web interface, typed and voice prompts, and the AI's feedback. OfficeAssistant has no MCP server of its own.

OfficeAssistant starts `officebuild_mcp` over HTTP on port 7879, on the Docker network only, where its AI container reaches it. For development it also runs over standard input and output.

## Modules

| Module | Holds |
| --- | --- |
| `officebuild_maven_plugin` | Artifact `officebuild-maven-plugin`. Goals `officebuild:assemble`, the key command, which puts an application together from its components' definitions and writes the stacks to `target/officebuild/<environment>`; `officebuild:deploy`; `officebuild:destroy`; and `officebuild:user` |
| `officebuild_deployer` | Deploys what the key command wrote into an AWS account, through CloudFormation change sets, and removes it again. Java API `Deployer` |
| `officebuild_mcp` | An MCP server any AI agent can use to build, deploy, remove and add users, with passwords typed by the person on a page of its own, never through the AI. It coordinates each component's own MCP server |

Each component still writes its own definition while building, with OfficeCloud's `officecloud:describe`.
So an application's `pom.xml` names both plugins:

```xml
<!-- Describes this component's infrastructure while building -->
<plugin>
	<groupId>net.officefloor.cloud</groupId>
	<artifactId>officecloud-maven-plugin</artifactId>
	<executions>
		<execution>
			<goals>
				<goal>describe</goal>
			</goals>
		</execution>
	</executions>
</plugin>
<!-- Puts the application together, and deploys it -->
<plugin>
	<groupId>net.officefloor.build</groupId>
	<artifactId>officebuild-maven-plugin</artifactId>
	<configuration>
		<components>
			<component>.</component>
			<component>../web</component>
		</components>
		<application>my-application</application>
		<region>ap-southeast-2</region>
	</configuration>
</plugin>
```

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
