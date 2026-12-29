# The Maven plugin's goals

Every goal of `officebuild-maven-plugin`, from the plugin itself. Run one in the application's folder, such as `mvn -pl app officebuild:catalogue`.

Most people need only `run`, `catalogue`, `add`, `deploy` and `destroy`. Many of the rest serve [Office Assistant](https://officefloor.net) as it releases an application, and answer in one line of JSON.

## officebuild:add

Adds a component of the catalogue to the application, as a dependency in its pom.xml, without a version as its BOM manages it. The rest of the file is kept as it is. Adding it to the code, such as in Application.java, is done as its guide says. The answer is written as one line, OFFICEBUILD_CATALOGUE followed by its JSON: added or already_added, with the component's name, and plugIn when it has an installer or requires other components, so is then installed with officebuild:install, or a failure, not_found, not_gathered or not_added, with its message.

| Property | Is |
| --- | --- |
| `officebuild.name` | Name of the component to add. |

## officebuild:add-administrator

Makes an administrator of the live application by one of its ways, as sign-in-ways lists them. For OfficeAssistant's page, never the AI, as what is given is never the AI's to see. The answers to the way's fields are given in the environment variable ANSWERS_VARIABLE, as a JSON object, and the cookies of the live application in the web window in COOKIES_VARIABLE, as a browser sends them, so neither is on a command line. The person signed in is found by their session, only read. Neither is ever logged. Answers added, not_signed_in when no one is signed in to the live application in the web window, not_valid, with why in plain words, no_such_way, not_deployed, not_connected or failed.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.components` | The components: folders, relative to the project, or built jars. |
| `officebuild.emulatorAddress` | Address the application is served at on AWS Emulator, by a stand in, as AWS Emulator has no hosting. Never given for AWS. |
| `officebuild.emulatorPort` | Port of AWS Emulator, given only by tests. |
| `officebuild.environment` | Environment deployed. |
| `officebuild.name` | Name of the component. |
| `officebuild.outputDirectory` | Directory of the deployment, by default under the project. |
| `officebuild.profile` | AWS profile to sign in with. |
| `officebuild.region` | Region of the application. |
| `officebuild.way` | Id of the way. |

## officebuild:administrator

Makes the person's administrator user, in an AWS account signed in to as its root user, as no role may be taken signed in as root. The user has AWS's AdministratorAccess, and the password the person chose to sign in to the console. The user name and password are given in the environment, as USERNAME_VARIABLE and PASSWORD_VARIABLE, so the password is never on a command line. It is never logged. Answers one line, OFFICEBUILD_ADMINISTRATOR then JSON, with a fixed status: made, with the account and its console's signIn address, exists when a user of that name is already in the account, weak_password when the account's password policy refused it, or invalid_name when IAM does not allow the user name. Nothing is changed but for made. Failing, the status is not_connected or failed.

| Property | Is |
| --- | --- |
| `officebuild.emulatorPort` | Port of AWS Emulator to use in place of AWS. AWS when not given. |
| `officebuild.madeBy` | What made the user, tagged on it. |
| `officebuild.profile` | AWS profile signed in with, or AWS's usual credentials when not given. |

## officebuild:assemble

The key command: puts the application together from the definitions of its components, and writes the stacks to deploy with their manifest. Each component is a folder of the repository, holding its built definition, or a built jar carrying the definition of its version. Shared limits passed, such as too many WAF rules for the CloudFront plan, fail here, naming the components.

| Property | Is |
| --- | --- |
| `officebuild.components` | The components: folders, relative to the project, or built jars. |
| `officebuild.environment` | Environment the application is put together for. |
| `officebuild.outputDirectory` | Directory to write the stacks and manifest to. Defaults to target/officebuild/ . |

## officebuild:catalogue

Lists the components the application can be made from, gathered from the BOMs it imports, marking those it already uses. Given a name, gives that component's guide, configuration and services instead. Before an application exists, lists the components of the platform at this plugin's version. The answer is written as one line, OFFICEBUILD_CATALOGUE followed by its JSON: listed with its components, described with its component, or a failure, not_found or not_gathered, with its message.

| Property | Is |
| --- | --- |
| `officebuild.name` | Name of the component to describe. All are listed when not given. |

## officebuild:costs

Reads the account's costs, as AWS gives them, and keeps them in a file, so the MCP server's costs reads them there and AWS is asked no more. The costs are the whole account's, so no project is needed. Sign in fully, as who signed in says which sign up made the account, which a narrow role taken from it hides. Answers one line, OFFICEBUILD_COSTS then JSON, with a fixed status: billing_page, with the address of AWS's Billing page, for an account from AWS's new sign up, read, with the figures of the account's Budget, no_budget when it has none, or not_read. Failing, the status is not_connected or failed, and nothing is kept. Given officebuild.budget, it first sets the account's Budget, as AccountBudget#set. Refused, the status is not_an_amount, not_an_email or failed.

| Property | Is |
| --- | --- |
| `officebuild.budget` | Dollars a month to set the account's Budget to. Not changed when not given. |
| `officebuild.budgetEmail` | Where AWS emails about the Budget. Needed to make it, and otherwise kept when not given. |
| `officebuild.costsFile` | File keeping the costs read. |
| `officebuild.emulatorPort` |  |
| `officebuild.profile` | Profile to sign in to AWS with. AWS's usual credentials when not given. |

## officebuild:coverage

Works out how many of the lines changed since a commit the tests ran, for the back end and the front end each. The tests are run first, measured, with the environment variable net.officefloor.build.run.Coverage.FOLDER naming the folder this reads, by default target/officebuild/coverage of the folder the build starts in. Only lines holding code are counted. A changed line the tests never loaded counts as not run. The answer is written as one line, OFFICEBUILD_COVERAGE followed by its JSON: measured with backEnd and frontEnd, each giving its lines and those covered, or not_measured with its message. It never fails the build, as coverage is only recorded.

| Property | Is |
| --- | --- |
| `officebuild.since` | Commit the lines changed since are counted. |

## officebuild:deploy

Deploys the application into an AWS account: runs the key command, packages this project's code archive, then deploys through CloudFormation change sets. Run it in the project of the application's back end, which knows its libraries. Secrets to provide are read from environment variables named OFFICECLOUD_SECRET_ , and never logged.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application, naming its stacks. |
| `officebuild.components` | The components: folders, relative to the project, or built jars. |
| `officebuild.deployRole` | ARN of the role CloudFormation takes to make the application's resources, so the caller needs only to pass it, as the release pipeline's build does. The caller's own rights when not given. |
| `officebuild.emulatorAddress` | Address the application is served at on AWS Emulator, by a stand in, as AWS Emulator has no hosting. Never given for AWS. |
| `officebuild.emulatorPort` | Port of AWS Emulator to use in place of AWS, started if not running, such as to try going live end to end. AWS when not given. |
| `officebuild.environment` | Environment deployed. |
| `officebuild.outputDirectory` | Directory to write the deployment to. Defaults to target/officebuild/ . |
| `officebuild.permissionsBoundary` | ARN of the permissions boundary every role the application's stacks make carries, as the release pipeline's build gives. None when not given. |
| `officebuild.profile` | Profile to sign in to AWS with, such as one from aws configure sso. AWS's usual credentials when not given. |
| `officebuild.region` | Region of the application. |

## officebuild:deployed

Reads what is deployed of the application, as the release pipeline deployed it, from what was built here: its address, what the work after deployment would still ask, and whether an administrator is needed, as the application has a way of signing in, any way, and no administrator yet. Nothing is changed. Finding what would be asked may need more than reading the stacks, such as reading the users, so -Dofficebuild.asks=false reads only the address. Answers one line, OFFICEBUILD_DEPLOYED then JSON, with a fixed status: deployed, with address, unanswered and administratorNeeded, or not_deployed. Failing, the status is not_connected or failed.

| Property | Is |
| --- | --- |
| `officebuild.application` |  |
| `officebuild.asks` |  |
| `officebuild.components` |  |
| `officebuild.emulatorAddress` | Address the application is served at on AWS Emulator, by a stand in, as AWS Emulator has no hosting. Never given for AWS. |
| `officebuild.emulatorPort` |  |
| `officebuild.environment` |  |
| `officebuild.outputDirectory` |  |
| `officebuild.profile` |  |
| `officebuild.region` |  |

## officebuild:describe

Writes an OfficeFloor application's component definition into its built classes, so its jar carries the infrastructure of its own version. Runs OfficeCloud's describe at the OfficeCloud version of the platform this plugin is released with. So an application names only OfficeBuild's version, for both the platform and this plugin.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.component` | Name of the component. Defaults to the artifact id, in lower case with hyphens. |
| `officebuild.components` | The application's components, as officebuild:run takes them. Given, with the application, the build also describes what to run, so the black box tests and an IDE run it the same way. |

## officebuild:destroy

Removes the application from its AWS account for good, so it can be released again from a clean start: its stacks, its release pipeline, and the buckets, tables, log groups and roles named after it, with the secrets a deployment from this computer declared. The code's CodeCommit repository only given officebuild.deleteRepository. Only a person runs it. It is never offered to the AI. Nothing is removed unless officebuild.confirm is the application's name. Without it, what would be removed is listed, with a warning. It is best effort: it finds what OfficeBuild makes by the names it gives them now, so what was changed or added by hand, or named another way by an older version, may be left. The person checks AWS themselves after. The answer is written as one line, OFFICEBUILD_DESTROY followed by its JSON, with status: removed, confirm_needed, nothing_found, or a failure, not_connected when there is no AWS sign in, stack_not_removed when a stack could not be removed, so those after it were left, partly_removed when the stacks were removed but some of what they left was not, or failed, with its message. Each part found is in found, and each not removed in left, with AWS's own reason, for the person's AI to explain.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application, naming its stacks. |
| `officebuild.confirm` | The application's name again, typed by the person, to remove it. Without it, only what would be removed is listed. |
| `officebuild.deleteRepository` | Whether the code's CodeCommit repository is deleted too, leaving only the code on this computer. |
| `officebuild.emulatorPort` | Port of AWS Emulator to use in place of AWS, started if not running. AWS when not given. |
| `officebuild.environment` | Environment removed, for the secrets a deployment from this computer declared. |
| `officebuild.outputDirectory` | Directory the deployment was written to, if deployed from this computer. Defaults to target/officebuild/ . |
| `officebuild.profile` | Profile to sign in to AWS with. AWS's usual credentials when not given. |
| `officebuild.region` | Region of the application. |

## officebuild:domain

Chooses the domain the application is published at, asked at its first release once the person is signed in to AWS, before any plug in is set up, as a plug in such as Google's sign in names the address. The domain is kept with the code, in the hosting's settings, officecloud/lambda.properties, with its Route 53 hosted zone. * A domain bought through Route 53 has its hosted zone, so it is found and kept, answering ready. Not bought yet, it answers not_bought, so the person buys it in the AWS window. * A domain the person brings, -Dofficebuild.bring=true, is given a hosted zone. It answers name_servers, listing them for the person to set where they bought it, until the domain answers from them, then ready. * -Dofficebuild.domain=none keeps the address CloudFront gives, answering cloudfront. It is kept as the domain left blank, so every computer of the team knows it was chosen. * No domain given answers the one kept, ready or cloudfront, or not_chosen when none was ever chosen, asking AWS nothing. Answers not_valid for a name that is not a domain, or not_connected.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.bring` | Whether the person brings the domain, bought elsewhere. |
| `officebuild.components` | The components: folders, relative to the project, or built jars. |
| `officebuild.dnsServer` | DNS server to ask for the name servers a domain answers from, such as dns://127.0.0.1:5353 for a stand in. The computer's own when not given. |
| `officebuild.domain` | Domain to publish at, or NONE . |
| `officebuild.emulatorAddress` | Address the application is served at on AWS Emulator, by a stand in, as AWS Emulator has no hosting. Never given for AWS. |
| `officebuild.emulatorPort` | Port of AWS Emulator, given only by tests. |
| `officebuild.environment` | Environment deployed. |
| `officebuild.name` | Name of the component. |
| `officebuild.outputDirectory` | Directory of the deployment, by default under the project. |
| `officebuild.profile` | AWS profile to sign in with. |
| `officebuild.region` | Region of the application. |

## officebuild:fetch

Fetches a branch, main by default, from the application's CodeCommit repository, where the code is kept, into refs/remotes/codecommit/ and its name. The folder's own branches are left as they are, so whoever asked decides how to take it in, such as an upgrade that reached main while a change was under way. Answers one line, OFFICEBUILD_FETCH then JSON, with a fixed status: fetched, or not_found when the repository has no such branch. Failing, the status is gone when CodeCommit has no repository of the application's name, never answered when CodeCommit refuses, not_connected, or failed.

| Property | Is |
| --- | --- |
| `officebuild.application` |  |
| `officebuild.branch` |  |
| `officebuild.emulatorPort` |  |
| `officebuild.profile` |  |
| `officebuild.region` |  |

## officebuild:history

Reads the migrations applied to the live application's database, from its Flyway history, only reading, so a release's migrations can be checked against what is live with officebuild:schema. Nothing is changed. Connecting to DSQL needs the full sign in. Answers one line, OFFICEBUILD_HISTORY then JSON, with a fixed status: read, with applied, each migration with its version, script and checksum, in the order applied, none when the application has no database yet, or not_deployed. Failing, the status is not_connected or failed.

| Property | Is |
| --- | --- |
| `officebuild.application` |  |
| `officebuild.components` |  |
| `officebuild.emulatorPort` |  |
| `officebuild.environment` |  |
| `officebuild.outputDirectory` |  |
| `officebuild.profile` |  |
| `officebuild.region` |  |

## officebuild:install

Installs a component the application's pom.xml now uses, running the installer of each component it requires first, then its own. Each installer may run again, keeping what is already set. Answers installed, with the components installed in order, the settings files changed, and each need with whether it is given.

| Property | Is |
| --- | --- |
| `officebuild.name` | Name of the component. |

## officebuild:investigate

Makes the read only role, officebuild-investigate, or brings it up to date, so the AI can look at the account in the AWS console while looking into a problem with the person. It reads everything AWS's read only policy allows, but the application's data, its people and secrets. It is one in each account, taken from the person's sign in for an hour at most. Needs the full rights of the person's sign in. Answers one line, OFFICEBUILD_INVESTIGATE then JSON, with a fixed status: ready, with the role's ARN. Failing, the status is not_connected or failed.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.emulatorPort` | Port of AWS Emulator to use in place of AWS. AWS when not given. |
| `officebuild.profile` | AWS profile signed in with, or AWS's usual credentials when not given. |
| `officebuild.region` | AWS Region of the application. |

## officebuild:needs

Lists the needs of a component the application uses, and those of each component it requires, with whether each is given: given or missing for a setting, and in_aws for a secret or file, which is checked once connected. Answers needs.

| Property | Is |
| --- | --- |
| `officebuild.name` | Name of the component. |

## officebuild:operations

Reads the stack that runs the application, -operations, and how its release pipeline's latest run went. Given officebuild.setUp, makes it, or upgrades an older one, which needs the full rights of the person's sign in. Setting up first makes the code's CodeCommit repository when it is not there, which no stack holds, adding repository made, so a repository deleted is made again, for the code on this computer to be pushed to. The answer is written as one line, OFFICEBUILD_OPERATIONS followed by its JSON: the status, none, current, older or newer, and the pipeline's latest run, none, running, succeeded, image_not_found, deploy_failed or failed. Setting up adds set_up, made, upgraded or unchanged. Once made, version is the stack's own version, application and region where its code and pipeline are, and narrow_role names the role the person's sign in takes day to day. Given officebuild.commit, the run is the latest of that commit, none until the pipeline starts it, with the action running, CheckVersion or Deploy. While deploying, parts_made and parts_of are how many of the application's parts AWS has made, once its log tells. Given officebuild.startRun, a run is started first, deploying the commit given, or the release branch as it now is, adding started. Nothing else starts a run: pushing starts nothing. officebuild.pipelineEndpoint names a stand in for CodePipeline, as AWS Emulator can not run the pipeline's builds. A failure is not_connected when there is no AWS sign in, newer when a newer OfficeBuild made it, not_set_up when starting a run with no operations stack, or failed, with its message.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.commit` | Commit whose run is answered, rather than the latest run. |
| `officebuild.emulatorPort` | Port of AWS Emulator to use in place of AWS. AWS when not given. |
| `officebuild.imageRepository` | Repository of the build images, such as one in the account's own ECR for a trial. OfficeFloor's in Amazon ECR Public when not given. |
| `officebuild.version` | Version of OfficeBuild the application names, whose build image the deploy starts on. This plugin's own version when not given. |
| `officebuild.pipelineEndpoint` | Address of a stand in for CodePipeline, where AWS Emulator can not run the pipeline. |
| `officebuild.profile` | AWS profile signed in with, or AWS's usual credentials when not given. |
| `officebuild.region` | AWS Region of the application. |
| `officebuild.setUp` | Whether to make the operations stack, or upgrade an older one. |
| `officebuild.startRun` | Whether to start a run, deploying commit , or the release branch as it now is. |

## officebuild:provide-secret

Saves a need of a component that is a secret or a file straight to AWS, as the person gives it while the release goes live, never through the AI and never kept on this computer. A secret is given in the environment variable SECRET_VARIABLE. A file is given by its path, and read by the component's own code into the secrets it names. Answers saved, with the secrets saved, never their values, not_valid, with why in plain words, never quoting what was given, not_secret when the need is not a secret or file of the component, not_read when the application as built reads none of its secrets, so is built first, or not_connected.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.components` | The components: folders, relative to the project, or built jars. |
| `officebuild.emulatorAddress` | Address the application is served at on AWS Emulator, by a stand in, as AWS Emulator has no hosting. Never given for AWS. |
| `officebuild.emulatorPort` | Port of AWS Emulator, given only by tests. |
| `officebuild.environment` | Environment deployed. |
| `officebuild.file` | File the person gave, for a need that is a file. |
| `officebuild.name` | Name of the component. |
| `officebuild.need` | Id of the need. |
| `officebuild.outputDirectory` | Directory of the deployment, by default under the project. |
| `officebuild.profile` | AWS profile to sign in with. |
| `officebuild.region` | Region of the application. |

## officebuild:push

Pushes a branch to the application's CodeCommit repository, which no stack holds, so removing the application never touches it. A push starts nothing: the release pipeline deploys the release branch only when a run is started, with officebuild:operations. Given officebuild.delete, the branch is deleted from the repository in place of pushed, such as the release branch once released. Given officebuild.force, the branch replaces the repository's, as for a prototype's branch, which going back rewrites. Given officebuild.lease, a commit, or none for a branch that must not be there, the push or delete is made only if the repository's branch is still as that, else is rejected, as for the release branch, the lock. The push is signed from Java, so no AWS command line is needed. The answer is written as one line, OFFICEBUILD_PUSH followed by its JSON: pushed, or deleted, also when it was not there, or a failure, not_connected when there is no AWS sign in, gone when CodeCommit has no repository of the application's name, never answered when CodeCommit refuses, rejected when the repository has changes the branch has not, or failed, with its message.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application, naming its repository. |
| `officebuild.branch` | Branch pushed. |
| `officebuild.delete` | Whether the branch is deleted from the repository, in place of pushed. |
| `officebuild.emulatorPort` | Port of AWS Emulator to use in place of AWS, started if not running, such as to try going live end to end. AWS when not given. |
| `officebuild.force` | Whether the branch replaces the repository's, even losing what it has of it that this has not, as for a prototype's branch, which going back rewrites. |
| `officebuild.lease` | Commit the repository's branch must be at for the push or delete to be made, or LEASE_NONE for a branch that must not be there. Not given, a push only adds to the branch, unless force d. |
| `officebuild.profile` | AWS profile signed in with, or AWS's usual credentials when not given. |
| `officebuild.region` | AWS Region of the repository, as the application's. |

## officebuild:quality

Checks the quality of a module's code: its Java with PMD, and, when it holds a package.json, its front end, formatted with Prettier then checked with ESLint, and, when it holds database migrations in src/main/resources/db/migration, that they hold only what Aurora DSQL accepts, with AWS's dsql-lint. The rules are OfficeBuild's, never the application's, so it has no settings and can not be skipped. Each problem is written as an error, with its file, line and rule, and any fails the build.

## officebuild:remove

Removes a component from the application: runs its remover, then that of each component only it brought that nothing else requires, deletes each one's own settings file, and takes its dependency out of the pom.xml. Answers removed, with the components removed, or required_by, naming those still requiring it, with nothing changed.

| Property | Is |
| --- | --- |
| `officebuild.name` | Name of the component. |

## officebuild:restore

Restores what officebuild:save saved into an account where the application is not deployed, as a release goes live: the code's repository with every branch saved, the secrets the person gave, asked for again, the release pipeline, then a run of it deploying MAIN_BRANCH, then each part's data. MAIN_BRANCH is deployed, as it only ever holds what went live, and what a failed release left applied to the database that is live. Each secret's value is in the environment, as officebuild:deploy reads it, and each answer, such as a restored user's password, in the variable an net.officefloor.cloud.cloudformation.AfterDeploymentAsk of its name reads. For the end to end tests for now. Answers one line starting ANSWER_LINE, with its status: restored, secrets_needed with the needs, deploy_failed with the run, not_connected or failed.

| Property | Is |
| --- | --- |
| `officebuild.application` |  |
| `officebuild.components` |  |
| `officebuild.emulatorPort` |  |
| `officebuild.environment` |  |
| `officebuild.imageRepository` |  |
| `officebuild.version` |  |
| `officebuild.outputDirectory` |  |
| `officebuild.pipelineEndpoint` |  |
| `officebuild.profile` |  |
| `officebuild.region` |  |
| `officebuild.saved` |  |

## officebuild:run

Runs the application locally, as on AWS, until stopped, through net.officefloor.build.run.LocalRun: ensures AWS Emulator is running, removes what the application deployed to it before, deploys what the function uses, loads the seed data from seed, puts back the usage kept in changes, then runs the function behind a local function URL serving the front end. Stopping it leaves the emulator running. Run it in the project of the application's back end, once built. Each status is written as one line, OFFICEBUILD_RUN followed by its JSON, so a tool can follow it: running with the address, or a failure such as seed_not_loaded with its message.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application, naming its stacks. |
| `officebuild.applicationFolder` | Folder of the application: holding seed and changes. Where Maven is run, by default. |
| `officebuild.change` | Change being worked on, whose usage is put back, such as 2026-12-04T10-15-00Z. |
| `officebuild.components` | The components: folders, relative to the project, or built jars. |
| `officebuild.debug` | Port a debugger attaches to the function on, on loopback only. None when not given. |
| `officebuild.emulator` | How AWS Emulator runs: auto, the installed emulator if found otherwise Docker, installed or docker. |
| `officebuild.emulatorPort` | Port of AWS Emulator. |
| `officebuild.port` | Port the application is on. |
| `officebuild.prompt` | Prompt whose change is tried, as / , keeping the usage lines. None are kept when not given. |
| `officebuild.requests` | File each request the application answers is added to, one JSON line each, so an attack on it is proven made. None are recorded when not given. |
| `officebuild.served` | Serves the application as deployed to AWS Emulator, at this address, in place of deploying it, as a stand in for its hosting, which AWS Emulator lacks. Nothing deployed is changed. Never for AWS. |
| `officebuild.startedFrom` | Prompt the change started from, as / , whose usage is also put back. |

## officebuild:save

Saves what is deployed of the application into a folder: every branch of the code's repository, each part's data as seed data, and the names of the secrets the person gave. Never a secret's value or a password, which officebuild:restore asks for again. For the end to end tests for now, which save a stage once reached and restore it in place of replaying every step. Answers one line starting ANSWER_LINE, with its status: saved, not_connected or failed.

| Property | Is |
| --- | --- |
| `officebuild.application` |  |
| `officebuild.components` |  |
| `officebuild.emulatorPort` |  |
| `officebuild.environment` |  |
| `officebuild.outputDirectory` |  |
| `officebuild.profile` |  |
| `officebuild.region` |  |
| `officebuild.saved` |  |

## officebuild:schema

Checks a release's migrations can be applied while the code that is live keeps running, as net.officefloor.cloud.database.SchemaPath does, on the PostgreSQL standing in for DSQL. Run it in the project of the code that is live, such as a worktree of the commit that last went live, so its class path holds the live code's entities and the migrations it went live with. The release's migrations are read from their folder. Answers one line, OFFICEBUILD_SCHEMA then JSON, with a fixed status: checked, with the path of migrations applied after the start, or migration_changed, migration_missing, migration_out_of_order, migration_refused, schema_cleaned_too_soon or schema_path_differs, each with its message and the migration when known. not_checked when it could not be checked.

| Property | Is |
| --- | --- |
| `officebuild.databasePort` | Port of the database used only for the check. |
| `officebuild.history` | File of the migrations applied to the database that is live, as officebuild:history answers them: applied, each with its version, script and checksum. A checksum not given is not checked. None applied beyond the live code's when not given. |
| `officebuild.releaseMigrations` | Folder of the release's migrations. |

## officebuild:secrets

Lists each secret the application reads that is given, such as Google's client secret, and whether it is in AWS, never reading a value. So the release asks the person only for what is missing, and a release from another computer of the team, finding all there, asks nothing. Each need of a component that is a secret or a file is listed with its component, in_aws once each of its secrets is, else missing. Any other secret the application reads that is given is listed in others. Answers secrets, with missing the count missing, or not_connected.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.components` | The components: folders, relative to the project, or built jars. |
| `officebuild.emulatorAddress` | Address the application is served at on AWS Emulator, by a stand in, as AWS Emulator has no hosting. Never given for AWS. |
| `officebuild.emulatorPort` | Port of AWS Emulator, given only by tests. |
| `officebuild.environment` | Environment deployed. |
| `officebuild.name` | Name of the component. |
| `officebuild.outputDirectory` | Directory of the deployment, by default under the project. |
| `officebuild.profile` | AWS profile to sign in with. |
| `officebuild.region` | Region of the application. |

## officebuild:security

Runs the security tools that are not AI over the application: for now, looking for secrets left in its files. The static security rules are part of officebuild:quality, so any breach of them already fails. Each finding has a severity, critical, high, medium or low, and never holds the secret itself. Which severities must be fixed is decided by what runs it, so it never fails the build. The answer is written as one line, OFFICEBUILD_SECURITY followed by its JSON: scanned with its findings, or not_scanned with its message.

## officebuild:setting

Gives a need of a component that is a setting, such as the domain of sign in, keeping it in the settings file of the component reading it. A secret or file is never given here, as it goes straight to AWS. Answers saved, not_valid, or not_setting when the need is not a setting of the component.

| Property | Is |
| --- | --- |
| `officebuild.name` | Name of the component. |
| `officebuild.need` | Id of the need. |
| `officebuild.value` | Value of the setting. |

## officebuild:sign-in-ways

Lists the ways the live application has of making an administrator, as the parts signing people in declare them, knowing none itself. Each has its id and label, and either the signInAddress to sign in at in the web window, or the fields to type on OfficeAssistant's page, each with its name, label and whether it is secret. Answers ways, with the ways, none when the application has no way of signing in, or not_deployed or not_connected.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.components` | The components: folders, relative to the project, or built jars. |
| `officebuild.emulatorAddress` | Address the application is served at on AWS Emulator, by a stand in, as AWS Emulator has no hosting. Never given for AWS. |
| `officebuild.emulatorPort` | Port of AWS Emulator, given only by tests. |
| `officebuild.environment` | Environment deployed. |
| `officebuild.name` | Name of the component. |
| `officebuild.outputDirectory` | Directory of the deployment, by default under the project. |
| `officebuild.profile` | AWS profile to sign in with. |
| `officebuild.region` | Region of the application. |

## officebuild:usage

Asks what was done in the application last run locally, with a Logs Insights query of its log group in AWS Emulator, as officebuild:run started it. The answer is written as one line, OFFICEBUILD_USAGE followed by its JSON: answered with its rows, or a failure, not_run or query_failed, with its message.

| Property | Is |
| --- | --- |
| `officebuild.days` | How many days back to look. The lines are kept 30 days. |
| `officebuild.query` | Logs Insights query, such as filter ispresent(usage) \| stats count(*) by usage, prompt. |

## officebuild:user

Adds a user to the deployed application, or sets a new password for one, optionally as an administrator. Such as a tester joining a team, or someone locked out. No email is sent. Asks for the user name, password and whether an administrator, never showing the password and asking for it twice. Or reads them from OFFICECLOUD_USER_USERNAME, OFFICECLOUD_USER_PASSWORD and OFFICECLOUD_USER_ADMINISTRATOR, such as in CI.

| Property | Is |
| --- | --- |
| `officebuild.application` | Name of the application. |
| `officebuild.components` | The components: folders, relative to the project, or built jars. The key command runs first, so the user is added with what was just built. |
| `officebuild.emulatorPort` | Port of AWS Emulator to use in place of AWS, started if not running, such as to try going live end to end. AWS when not given. |
| `officebuild.environment` | Environment the user is added to. |
| `officebuild.outputDirectory` | Directory the deployment was written to. Defaults to target/officebuild/ . |
| `officebuild.profile` | Profile to sign in to AWS with. AWS's usual credentials when not given. |
| `officebuild.region` | Region of the application. |

## officebuild:values

Gives the values a component works out for elsewhere, such as the address a provider's console needs, so the AI never guesses one. Answers values, or no_region before the application's Region is set.

| Property | Is |
| --- | --- |
| `officebuild.address` | Address of the application, once live. The domain chosen for it is used in its place, as that is where it is found, known before it is first live. |
| `officebuild.name` | Name of the component. |
| `officebuild.region` | Region of the application. |
