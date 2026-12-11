#!/usr/bin/env bash
#
# Builds the release pipeline's build image for this version of the platform, tagged
# public.ecr.aws/officefloor/officebuild:<version>, filled by building the template's
# application at that version. See The operations stack in docs/design.md.
#
# Until the platform is published, in step 17 of Building it in OfficeAssistant's
# docs/lifecycle.md, it takes the platform from the local Maven repository and
# @officefloor packages from the local registry. Install OfficeBuild and the
# template first, and set OFFICEBUILD_NPM_REGISTRY for another registry.
# Uses Docker, or Podman when Docker is not installed. Set CONTAINER_ENGINE to choose.

set -euo pipefail
cd "$(dirname "$0")"

ENGINE="${CONTAINER_ENGINE:-}"
if [[ -z "$ENGINE" ]]; then
	if command -v docker > /dev/null; then
		ENGINE=docker
	elif command -v podman > /dev/null; then
		ENGINE=podman
	else
		echo "Neither Docker nor Podman is installed." >&2
		exit 1
	fi
fi

VERSION="$(sed -n 's|.*<revision>\(.*\)</revision>.*|\1|p' ../platform/pom.xml | head -1)"
M2="${HOME}/.m2/repository"
TEMPLATE="$M2/net/officefloor/build/template/$VERSION/template-$VERSION.zip"
if [[ ! -f "$TEMPLATE" ]]; then
	echo "No template $VERSION in $M2. Install it with: mvn -f ~/OfficeTemplate/release/pom.xml install" >&2
	exit 1
fi

# What the build is given
CONTEXT="../target/build-image"
rm -rf "$CONTEXT"
mkdir -p "$CONTEXT/app" "$CONTEXT/m2/net"
cp Dockerfile "$CONTEXT/"
unzip -q "$TEMPLATE" -d "$CONTEXT/app"
REGISTRY=""
if [[ "$VERSION" == *-SNAPSHOT ]]; then
	# Only what is built on this computer: OfficeFloor itself is released
	mkdir -p "$CONTEXT/m2/net/officefloor"
	cp -r "$M2/net/officefloor/build" "$M2/net/officefloor/cloud" "$CONTEXT/m2/net/officefloor/"
	REGISTRY="${OFFICEBUILD_NPM_REGISTRY:-http://127.0.0.1:4873/}"
	curl --silent --fail --output /dev/null "${REGISTRY%/}/@officefloor%2fofficecloud-vite" || {
		echo "No @officefloor/officecloud-vite in $REGISTRY." >&2
		echo "Start it with ~/OfficeBootstrap/try.sh --local, and put it there with ~/OfficeCloud/frontend/vite-plugin/install-local.sh" >&2
		exit 1
	}
fi

IMAGE="public.ecr.aws/officefloor/officebuild:$VERSION"
"$ENGINE" build --network host --build-arg "LOCAL_REGISTRY=$REGISTRY" --tag "$IMAGE" "$CONTEXT"
echo
echo "Built $IMAGE"
