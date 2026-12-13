#!/usr/bin/env bash
#
# Pushes the build image of this version of the platform, built by build.sh, to
# the repository officebuild in an AWS account's own ECR, in the region its
# application runs in. Until step 17 of Building it in OfficeAssistant's
# docs/lifecycle.md publishes the images to ECR Public, the operations stack of
# a SNAPSHOT takes its build image from there. See The operations stack in
# docs/design.md.
#
# Usage: push.sh <region>
#
# Signs in to AWS as the AWS command line does, so set AWS_PROFILE to choose the
# account. Makes the repository when it is missing. ECR keeps the image, about
# 1 GB, for about 10 US cents a month, and expires the one each push replaces
# after a day. Remove it with:
#   aws ecr delete-repository --repository-name officebuild --force --region <region>
# Uses Docker, or Podman when Docker is not installed. Set CONTAINER_ENGINE to choose.

set -euo pipefail
cd "$(dirname "$0")"

REGION="${1:-}"
if [[ -z "$REGION" ]]; then
	echo "Usage: $0 <region>, the region the application runs in, such as ap-southeast-2" >&2
	exit 1
fi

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
IMAGE="public.ecr.aws/officefloor/officebuild:$VERSION"
if ! "$ENGINE" image inspect "$IMAGE" > /dev/null 2>&1; then
	echo "No image $IMAGE. Build it first with $(pwd)/build.sh" >&2
	exit 1
fi

ACCOUNT="$(aws sts get-caller-identity --query Account --output text)"
REGISTRY="$ACCOUNT.dkr.ecr.$REGION.amazonaws.com"
TARGET="$REGISTRY/officebuild:$VERSION"
echo "Pushing $IMAGE to $TARGET"

if ! aws ecr describe-repositories --repository-names officebuild --region "$REGION" > /dev/null 2>&1; then
	aws ecr create-repository --repository-name officebuild --region "$REGION" \
		--image-tag-mutability MUTABLE > /dev/null
	echo "Made the repository officebuild"
fi

# Each push moves the tag, leaving the image before it untagged, so ECR expires those after a day
aws ecr put-lifecycle-policy --repository-name officebuild --region "$REGION" --lifecycle-policy-text \
	'{"rules":[{"rulePriority":1,"description":"Expire images left untagged by a later push","selection":{"tagStatus":"untagged","countType":"sinceImagePushed","countUnit":"days","countNumber":1},"action":{"type":"expire"}}]}' \
	> /dev/null

aws ecr get-login-password --region "$REGION" | "$ENGINE" login --username AWS --password-stdin "$REGISTRY"
"$ENGINE" tag "$IMAGE" "$TARGET"
# A push resumes, keeping the layers already pushed, so a dropped connection is tried again
for TRY in 1 2 3 4 5; do
	if "$ENGINE" push "$TARGET"; then
		break
	elif [[ "$TRY" == 5 ]]; then
		echo "Could not push $TARGET. Check this computer's connection, then run this again." >&2
		exit 1
	fi
	echo "Push failed, trying again in 10 seconds"
	sleep 10
done
"$ENGINE" logout "$REGISTRY" > /dev/null

echo
echo "Pushed $TARGET"
