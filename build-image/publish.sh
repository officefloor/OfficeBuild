#!/usr/bin/env bash
#
# Publishes the build image of a released version of the platform, built by
# build.sh, to Amazon ECR Public, where every person's release pipeline takes it
# from. Run by the release job. See The operations stack in docs/design.md.
#
# Usage: publish.sh <version>
#
# A version already published is left as it is, never replaced, as pipelines name
# its image by digest. So the job can be run again.
#
# Signed in to AWS already, as the role build-image/publisher.yaml makes, and
# signed in to public.ecr.aws.

set -euo pipefail

VERSION="${1:-}"
if [[ ! "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
	echo "Usage: $0 <version>, a released one such as 1.0.0: $VERSION" >&2
	exit 1
fi
NAME="officefloor/officebuild"
IMAGE="public.ecr.aws/$NAME:$VERSION"

# Read as the release pipeline reads it, signed in as nobody
published() {
	local token
	token="$(curl --silent --show-error --fail --retry 3 "https://public.ecr.aws/token/?scope=repository:$NAME:pull" | jq --raw-output .token)"
	curl --silent --show-error --head --output /dev/null --write-out '%{http_code}' --retry 3 \
		--header "Authorization: Bearer $token" \
		--header "Accept: application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json" \
		"https://public.ecr.aws/v2/$NAME/manifests/$VERSION"
}

STATUS="$(published)"
if [[ "$STATUS" == 200 ]]; then
	echo "$IMAGE is already published"
	exit 0
elif [[ "$STATUS" != 404 ]]; then
	echo "Amazon ECR Public answered $STATUS for $IMAGE. Run this job again" >&2
	exit 1
fi

docker push "$IMAGE"

# Anyone can take it, as release pipelines do
for _ in $(seq 30); do
	STATUS="$(published)"
	if [[ "$STATUS" == 200 ]]; then
		echo "Published $IMAGE"
		exit 0
	fi
	sleep 5
done
echo "Pushed $IMAGE, but it can not be read: $STATUS. Check the repository is public, with the alias officefloor" >&2
exit 1
