# Deploy to AWS

You will put the application live in your own AWS account. What it uses there, you pay AWS for. A small application is chosen to fit within AWS's free allowances, but check each component's page, and set a budget in AWS first.

## Before you start

Sign in to your AWS account from your computer, as a profile of the AWS command line. Use your own user, never the account's root user.

## Deploy it

Build it, then deploy:

```bash
mvn install
mvn -pl app officebuild:deploy -Dofficebuild.profile=<your AWS profile>
```

It gives the address once done. The first time takes 10 to 20 minutes, while CloudFront starts.

An application with secrets, such as Google's client secret for signing in, reads each from an environment variable, and never logs it. The variable is `OFFICECLOUD_SECRET_` and the secret's name, such as `OFFICECLOUD_SECRET_COGNITO_PROVIDER_GOOGLE_CLIENT_SECRET`. `officebuild:needs` lists what each component needs. The secret is then kept in your AWS account, so later deploys do not need it.

Every part is made by CloudFormation, through change sets, from what each component describes. To read it first, without an AWS account:

```bash
mvn -pl app officebuild:assemble
```

The templates are then in `app/target/officebuild/production`.

## Add a user

For an application people sign in to with a password:

```bash
mvn -pl app officebuild:user -Dofficebuild.profile=<your AWS profile>
```

It asks for the name, the password and whether they are an administrator. No email is sent.

## Take it down

This removes the application, and everything its people keep in it, for good. First, see what would be removed:

```bash
mvn -pl app officebuild:destroy -Dofficebuild.profile=<your AWS profile>
```

Then say the application's name to remove it:

```bash
mvn -pl app officebuild:destroy -Dofficebuild.profile=<your AWS profile> -Dofficebuild.confirm=my-shop
```

It finds what OfficeBuild makes by its name, so check in AWS after for anything you added by hand.

Next, [let an AI build it](/let-an-ai-build-it/).
