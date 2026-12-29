#!/usr/bin/env bash
#
# Builds the release pipeline's build image for this version of the platform, tagged
# public.ecr.aws/u7x5u0t4/officebuild:<version>, filled by building the template's
# application at that version. See The operations stack in docs/design.md.
#
# A SNAPSHOT takes the platform from the local Maven repository and @officefloor
# packages from the local registry. Install OfficeBuild and the template first,
# and set OFFICEBUILD_NPM_REGISTRY for another registry, and OFFICEBUILD_M2 for
# another Maven repository, as CI's.
#
# A released version, given in OFFICEBUILD_VERSION by the release job, takes only
# the template's zip from the local Maven repository, and all else from Maven
# Central and npm, as people's applications do.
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

property() {
	sed -n "s|.*<$1>\(.*\)</$1>.*|\1|p" ../platform/pom.xml | head -1
}
VERSION="${OFFICEBUILD_VERSION:-$(property revision)}"
TEMPLATE_VERSION="$(property template-version)"
M2="${OFFICEBUILD_M2:-${HOME}/.m2/repository}"
TEMPLATE="$M2/net/officefloor/build/template/$TEMPLATE_VERSION/template-$TEMPLATE_VERSION.zip"
if [[ ! -f "$TEMPLATE" && "$TEMPLATE_VERSION" != *-SNAPSHOT ]]; then
	# Released, so built by nobody here
	mvn -B -ntp -q org.apache.maven.plugins:maven-dependency-plugin:3.8.1:get -Dtransitive=false \
		"-Dartifact=net.officefloor.build:template:$TEMPLATE_VERSION:zip" "-Dmaven.repo.local=$M2"
fi
if [[ ! -f "$TEMPLATE" ]]; then
	echo "No template $TEMPLATE_VERSION in $M2. Install it with: mvn -f ~/OfficeTemplate/release/pom.xml install" >&2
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
	# Only what is built on this computer: OfficeBuild, OfficeCloud,
	# OfficeAuthentication, and the version of OfficeFloor OfficeCloud names,
	# without its tutorials
	mkdir -p "$CONTEXT/m2/net/officefloor"
	cp -r "$M2/net/officefloor/build" "$M2/net/officefloor/cloud" "$M2/net/officefloor/authentication" \
		"$CONTEXT/m2/net/officefloor/"
	CLOUD="$(property officecloud-version)"
	OFFICEFLOOR="$(sed -n 's|.*<officefloor-version>\(.*\)</officefloor-version>.*|\1|p' \
		"$M2/net/officefloor/cloud/bom/$CLOUD/bom-$CLOUD.pom" | head -1)"
	if [[ -z "$OFFICEFLOOR" ]]; then
		echo "No OfficeCloud $CLOUD in $M2, naming its OfficeFloor." >&2
		exit 1
	fi
	(cd "$M2" && find net/officefloor -path net/officefloor/build -prune -o -path net/officefloor/cloud -prune \
		-o -path net/officefloor/authentication -prune -o -path net/officefloor/tutorial -prune -o -type d -name "$OFFICEFLOOR" -print) \
		| while read -r folder; do
			mkdir -p "$CONTEXT/m2/$(dirname "$folder")"
			cp -r "$M2/$folder" "$CONTEXT/m2/$folder"
		done
	REGISTRY="${OFFICEBUILD_NPM_REGISTRY:-http://127.0.0.1:4873/}"
	curl --silent --fail --output /dev/null "${REGISTRY%/}/@officefloor%2fofficecloud-vite" || {
		echo "No @officefloor/officecloud-vite in $REGISTRY." >&2
		echo "Start it with ~/OfficeBootstrap/try.sh --local, and put it there with ~/OfficeCloud/frontend/vite-plugin/install-local.sh" >&2
		exit 1
	}
fi

IMAGE="public.ecr.aws/u7x5u0t4/officebuild:$VERSION"
"$ENGINE" build --network host --build-arg "LOCAL_REGISTRY=$REGISTRY" \
	--build-arg "OFFICEBUILD_VERSION=$VERSION" --tag "$IMAGE" "$CONTEXT"
echo
echo "Built $IMAGE"
