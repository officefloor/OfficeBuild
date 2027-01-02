#!/usr/bin/env bash
#
# Gets ready what a repository depends on from the other OfficeFloor projects.
# A version on Maven Central is used from there, as everyone using it does. One
# that is not has its project cloned beside this one, and the latest built into
# the local Maven repository, without its tests. Should the latest have moved on
# from the version named, this fails, so the version named is updated to it.
#
# Only for CI, on pull requests and main. Releasing (release.yml) never runs this,
# as all it depends on must already be on Maven Central.
#
# The same in OfficeAuthentication, OfficeTemplate, OfficeBuild and OfficeCloudCheck.
#
# Usage: .github/unreleased.sh, in a checkout whose folder has the repository's name

set -euo pipefail

if [[ -z "${GITHUB_ENV:-}" ]]; then
	echo "Only for CI, as it replaces what is in the local Maven repository" >&2
	exit 1
fi

SELF="$(cd "$(dirname "$0")/.." && pwd)"
ROOT="$(dirname "$SELF")"
SELF="$(basename "$SELF")"
CENTRAL="https://repo.maven.apache.org/maven2/net/officefloor"

# In the order they are built: the property naming its version, the project, the
# pom.xml holding its latest version, and what is looked for on Maven Central
PROJECTS=(
	"officefloor-version OfficeFloor parent/pom.xml bom"
	"officecloud-version OfficeCloud bom/pom.xml cloud/bom"
	"officeauthentication-version OfficeAuthentication pom.xml authentication/bom"
	"template-version OfficeTemplate release/pom.xml build/template"
	"officebuild-version OfficeBuild platform/pom.xml build/platform"
)

declare -A READY

# The values of a property in a project's pom.xml files, which should be one
named() {
	(cd "$ROOT/$1" && git ls-files -z 'pom.xml' '*/pom.xml' | xargs -0 sed -n "s|.*<$2>\([^<]*\)</$2>.*|\1|p" | sort -u)
}

# OfficeCloud's build publishes its Vite plugin to a local registry, as on a
# developer's computer. pnpm then takes @officefloor packages from there
use_local_registry() {
	mkdir -p ~/.config/pnpm
	cat > ~/.config/pnpm/config.yaml <<-'EOF'
		registries:
		  "@officefloor": http://127.0.0.1:4873/
		minimumReleaseAgeExclude:
		  - "@officefloor/*"
	EOF
	export OFFICEBUILD_NPM_REGISTRY="http://127.0.0.1:4873/"
}

# Gets ready all a project names
ready() {
	local PROJECT="$1" ENTRY PROPERTY NEEDED POM ARTIFACT VERSION LATEST STATUS
	for ENTRY in "${PROJECTS[@]}"; do
		read -r PROPERTY NEEDED POM ARTIFACT <<< "$ENTRY"
		[[ "$NEEDED" != "$PROJECT" ]] || continue
		VERSION="$(named "$PROJECT" "$PROPERTY")"
		[[ -n "$VERSION" ]] || continue
		if [[ ! "$VERSION" =~ ^[0-9]+(\.[0-9]+)+(-[A-Za-z0-9.]+)?$ ]]; then
			echo "::error::$PROJECT must name one version of $NEEDED, in $PROPERTY, and names: $VERSION"
			exit 1
		fi
		[[ -z "${READY["$NEEDED $VERSION"]:-}" ]] || continue

		STATUS="$(curl -sSL --retry 5 --retry-all-errors -o /dev/null -w '%{http_code}' \
			"$CENTRAL/$ARTIFACT/$VERSION/${ARTIFACT##*/}-$VERSION.pom")"
		case "$STATUS" in
			200) echo "::notice::$NEEDED $VERSION, from Maven Central" ;;
			404)
				[[ -d "$ROOT/$NEEDED" ]] \
					|| git clone --quiet --depth 1 "https://github.com/officefloor/$NEEDED.git" "$ROOT/$NEEDED"
				LATEST="$(sed -n 's|.*<revision>\(.*\)</revision>.*|\1|p' "$ROOT/$NEEDED/$POM" | head -n 1)"
				if [[ "$LATEST" != "$VERSION" ]]; then
					echo "::error::$PROJECT names $NEEDED $VERSION, which is not on Maven Central, and the latest is $LATEST. Update $PROPERTY in $PROJECT to $LATEST"
					exit 1
				fi
				echo "::notice::$NEEDED $VERSION is not on Maven Central, so building the latest"
				# The template's build only packages its files, so needs nothing else
				[[ "$NEEDED" == OfficeTemplate ]] || ready "$NEEDED"
				[[ "$NEEDED" != OfficeCloud ]] || use_local_registry
				echo "::group::Build $NEEDED"
				"$ROOT/$NEEDED/build-local.sh"
				echo "::endgroup::"
				;;
			*)
				echo "::error::Maven Central answered $STATUS for $NEEDED $VERSION. Run this again"
				exit 1
				;;
		esac
		READY["$NEEDED $VERSION"]=true
	done
}

# npm has the Vite plugin of a released OfficeCloud
export OFFICEBUILD_NPM_REGISTRY="https://registry.npmjs.org/"
ready "$SELF"

# For this project's own build, which makes OfficeBuild's build image
echo "OFFICEBUILD_NPM_REGISTRY=$OFFICEBUILD_NPM_REGISTRY" >> "$GITHUB_ENV"
