#!/usr/bin/env bash
#
# Builds OfficeBuild on this computer, installing the platform, the tools and the MCP server into
# the local Maven repository.
# Runs no tests: test-local.sh does.
#
# OfficeBootstrap's build-all.sh runs this for every repository, in order,
# then each test-local.sh. So this repository decides how it is built.

set -euo pipefail
cd "$(dirname "$0")"

mvn -B -f bom/pom.xml install -DskipTests
# The release pipeline's build image, which the end to end tests deploy with
build-image/build.sh
