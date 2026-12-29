#!/usr/bin/env bash
#
# Tests OfficeBuild on this computer: every module, including seeding the template the platform names.
# Installs again once tested, as Maven does.
# Every repository is built first, with its build-local.sh, as OfficeBootstrap's
# build-all.sh does, so this tests against what was built here.

set -euo pipefail
cd "$(dirname "$0")"

# The front end's checker, installed for the tests that run it, then tested on its own
(cd officebuild_quality/web && pnpm install --frozen-lockfile && pnpm test)

mvn -B -f bom/pom.xml install

# What the tutorials of build.officefloor.net say to do, done
tutorials/test.sh
