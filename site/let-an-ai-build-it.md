# Let an AI build it

OfficeBuild has an MCP server, so any AI that speaks MCP builds, runs, tests and deploys the application as you would. It asks the same questions of the same tools, so it can not say something passed when it did not.

## Get the server

It is one file:

```bash
mvn org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy \
  -Dartifact=net.officefloor.build:officebuild_mcp:{{version}}:jar:server \
  -DoutputDirectory=$HOME/.officebuild
```

## Tell your AI of it

Most AI tools take a command to start, given the application's folder. For Claude Code, in that folder:

```bash
claude mcp add officebuild -- java -jar $HOME/.officebuild/officebuild_mcp-{{version}}-server.jar .
```

For others, the same as JSON:

```json
{
  "mcpServers": {
    "officebuild": {
      "command": "java",
      "args": ["-jar", "/home/you/.officebuild/officebuild_mcp-{{version}}-server.jar", "/home/you/my-shop"]
    }
  }
}
```

To keep it from your AWS account, add `--without-aws` before the folder. The tools that deploy and add users are then not offered.

## What it is given

| Tools | Do |
| --- | --- |
| `build`, `check` | Build it, and run every test with the quality of the code checked |
| `run`, `stop`, `request` | Run it on your computer, and send it a request |
| `usage`, `messages` | Say what was done in it, and what email it sent |
| `list_components`, `describe_component`, `add_component`, `remove_component` | Find a component, read its guide, add it and take it away |
| `provide`, `component_values` | Give a component a setting, and read what a provider's console needs |
| `live_migrations`, `costs` | Say what is live in the database, and what the account costs |
| `deploy`, `add_user` | Put it live, and add a user, their password typed by you on a page of your own computer |

No tool removes the application from AWS. That is only ever done [by you](/deploy-to-aws/#take-it-down).

## What it should read

The application's `AGENTS.md` is its guide. For more, point it at https://build.officefloor.net/llms.txt, which leads to the rest.

People who are not technical use [Office Assistant](https://officefloor.net), which does all of this for them.
