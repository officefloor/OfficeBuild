#!/usr/bin/env bash
#
# Follows the tutorials of build.officefloor.net, in site/, so what they say
# works: makes an application from the template, adds the endpoint in hello/ with
# its test, adds components, and builds it with every test, on AWS Emulator.
# Keep the commands here as the pages give them.
#
# Needs the template, OfficeCloud, OfficeAuthentication and OfficeBuild built
# first, as OfficeBootstrap's build-all.sh does.

set -euo pipefail
cd "$(dirname "$0")"
HERE="$PWD"
VERSION="$(sed -n 's|.*<revision>\(.*\)</revision>.*|\1|p' ../platform/pom.xml)"
TEMPLATE="$(sed -n 's|.*<template-version>\(.*\)</template-version>.*|\1|p' ../platform/pom.xml)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK"

echo "Make an application"
mvn -B -q org.apache.maven.plugins:maven-dependency-plugin:3.8.1:unpack \
	-Dartifact="net.officefloor.build:template:$TEMPLATE:zip" -DoutputDirectory=my-shop
cd my-shop
sed -i.before 's|<application>[^<]*</application>|<application>my-shop</application>|' app/pom.xml
sed -i.before "s|<officebuild-version>[^<]*</officebuild-version>|<officebuild-version>$VERSION</officebuild-version>|" pom.xml
grep -q '<application>my-shop</application>' app/pom.xml
test -x run-local

echo "Add an endpoint"
cp -R "$HERE/hello/." .

echo "Add a component"
mvn -B -pl app officebuild:catalogue | grep -q '"name":"storage"'
mvn -B -pl app officebuild:catalogue -Dofficebuild.name=storage | grep -q 'FileStore'
mvn -B -pl app officebuild:add -Dofficebuild.name=storage | grep '"status":"added"'
mvn -B -pl app officebuild:add -Dofficebuild.name=cognito | grep '"status":"added"'
mvn -B -pl app officebuild:add -Dofficebuild.name=password | grep '"status":"added"'
mvn -B -pl app officebuild:install -Dofficebuild.name=password | grep '"status":"installed"'
mvn -B -pl app officebuild:needs -Dofficebuild.name=password | grep '"status":"needs"'

echo "Test it"
(cd tests && pnpm install && pnpm exec playwright install chromium)
mvn -B install | tee build.log | grep -E '^ +[0-9]+ (passed|failed)|BUILD|ERROR'
grep -q 'says hello by name' build.log

echo "Read what would be deployed"
mvn -B -q -pl app officebuild:assemble
test -n "$(ls app/target/officebuild/production)"

echo "Let an AI build it"
mvn -B -q org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy \
	-Dartifact="net.officefloor.build:officebuild_mcp:$VERSION:jar:server" -DoutputDirectory="$WORK/officebuild"
test -f "$WORK/officebuild/officebuild_mcp-$VERSION-server.jar"
echo "Every step of the tutorials works"
