#!/usr/bin/env bash
#
# Takes an application down from an AWS account, so it can be released again
# from a clean start: its stacks, in the order they depend on each other, the
# buckets they hold, emptied first, and what they leave behind. For trying
# OfficeAssistant's release in a real account. Never run by OfficeAssistant.
#
# Usage: take-down.sh <application> <region>
#
# Every stack is removed. The code's CodeCommit repository is kept, as no stack
# removes it, unless asked: it then asks whether to delete it too, so only the
# code on this computer is left. OfficeAssistant makes it again from there.
#
# Signs in as the AWS command line does, so set AWS_PROFILE to choose the
# account, which needs an administrator. Lists all it will remove, and asks for
# the application's name before removing anything.
#
# Each stack is deleted as a role made for it, cleanup-<application>, as the
# roles a stack was deployed with may be gone, or not allowed all of it. The
# role is removed at the end. A CloudFront distribution on a paid flat-rate plan
# can only be deleted once the plan ends, at the end of the month.

set -euo pipefail

APP="${1:-}"
REGION="${2:-}"
if [[ -z "$APP" || -z "$REGION" || -n "${3:-}" ]]; then
	echo "Usage: $0 <application> <region>" >&2
	exit 1
fi
EDGE=us-east-1
ACCOUNT="$(aws sts get-caller-identity --query Account --output text)"
ROLE="cleanup-$APP"

# Stacks, in the order removed: the plan and alarm first, as they use the
# distribution, then the application, its code, its firewall, then its release
# pipeline and the older stack that kept its repository
STACKS=("$EDGE:$APP-edgelast" "$REGION:$APP" "$REGION:$APP-code" "$EDGE:$APP-edgefirst"
	"$REGION:$APP-operations" "$REGION:$APP-repository")

status() {
	aws cloudformation describe-stacks --region "$1" --stack-name "$2" \
		--query "Stacks[0].StackStatus" --output text 2> /dev/null || echo NONE
}

echo "In account $ACCOUNT, this removes the application $APP:"
FOUND=()
for ENTRY in "${STACKS[@]}"; do
	R="${ENTRY%%:*}"
	S="${ENTRY#*:}"
	STATE="$(status "$R" "$S")"
	if [[ "$STATE" != NONE ]]; then
		echo "  stack $S in $R ($STATE)"
		FOUND+=("$ENTRY")
	fi
done
HAS_CODE=false
if aws codecommit get-repository --region "$REGION" --repository-name "$APP" > /dev/null 2>&1; then
	HAS_CODE=true
fi
if [[ ${#FOUND[@]} -eq 0 && "$HAS_CODE" != true ]]; then
	echo "  nothing: no stack or repository is named $APP in $REGION or $EDGE. Check the application's name."
	exit 1
fi
echo "  what is left of it: buckets, tables, log groups and roles named after $APP"
echo
read -r -p "Type $APP to remove it: " CONFIRM
if [[ "$CONFIRM" != "$APP" ]]; then
	echo "Nothing removed."
	exit 1
fi
DELETE_CODE=false
if [[ "$HAS_CODE" == true ]]; then
	echo
	echo "The code's repository $APP, in CodeCommit, is kept unless you delete it."
	echo "Deleted, only the code on this computer is left, and it can not be got back."
	read -r -p "Type delete to delete the code's repository too, or press Enter to keep it: " CODE
	if [[ "$CODE" == delete ]]; then
		DELETE_CODE=true
	else
		echo "The code's repository is kept."
	fi
fi

# The role each stack is deleted as, removed however this ends
cleanup_role() {
	aws iam detach-role-policy --role-name "$ROLE" \
		--policy-arn arn:aws:iam::aws:policy/AdministratorAccess > /dev/null 2>&1 || true
	aws iam delete-role --role-name "$ROLE" > /dev/null 2>&1 || true
}
trap cleanup_role EXIT
if ! aws iam get-role --role-name "$ROLE" > /dev/null 2>&1; then
	aws iam create-role --role-name "$ROLE" --description "Removes the stacks of $APP, made by take-down.sh" \
		--assume-role-policy-document '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"cloudformation.amazonaws.com"},"Action":"sts:AssumeRole"}]}' \
		> /dev/null
fi
aws iam attach-role-policy --role-name "$ROLE" --policy-arn arn:aws:iam::aws:policy/AdministratorAccess
echo "Waiting for the role $ROLE to be ready"
sleep 15

# Empties a bucket, every version of every file, as a bucket must be empty to be deleted
empty_bucket() {
	local BUCKET="$1"
	aws s3api head-bucket --bucket "$BUCKET" > /dev/null 2>&1 || return 0
	echo "Emptying $BUCKET"
	aws s3 rm "s3://$BUCKET" --recursive --only-show-errors || true
	local VERSIONS
	while VERSIONS="$(aws s3api list-object-versions --bucket "$BUCKET" --max-items 500 --output json \
		--query '{Objects: [Versions[].{Key:Key,VersionId:VersionId}, DeleteMarkers[].{Key:Key,VersionId:VersionId}][]}')" \
		&& [[ "$(echo "$VERSIONS" | grep -c '"Key"')" -gt 0 ]]; do
		aws s3api delete-objects --bucket "$BUCKET" --delete "$VERSIONS" > /dev/null
	done
}

for ENTRY in "${FOUND[@]}"; do
	R="${ENTRY%%:*}"
	S="${ENTRY#*:}"
	for BUCKET in $(aws cloudformation list-stack-resources --region "$R" --stack-name "$S" \
		--query "StackResourceSummaries[?ResourceType=='AWS::S3::Bucket' && ResourceStatus!='DELETE_COMPLETE'].PhysicalResourceId" \
		--output text); do
		empty_bucket "$BUCKET"
	done
	echo "Removing $S in $R"
	aws cloudformation delete-stack --region "$R" --stack-name "$S" --role-arn "arn:aws:iam::$ACCOUNT:role/$ROLE"
	if ! aws cloudformation wait stack-delete-complete --region "$R" --stack-name "$S"; then
		echo "Could not remove $S. Its Events in CloudFormation, in $R, say why:" >&2
		aws cloudformation describe-stack-events --region "$R" --stack-name "$S" \
			--query "StackEvents[?ResourceStatus=='DELETE_FAILED'].[LogicalResourceId,ResourceStatusReason]" \
			--output text | head -5 >&2
		exit 1
	fi
done

# What stacks keep, or leave
if [[ "$DELETE_CODE" == true ]]; then
	echo "Removing the code's repository $APP"
	aws codecommit delete-repository --region "$REGION" --repository-name "$APP" > /dev/null
fi
for BUCKET in $(aws s3api list-buckets --query "Buckets[?starts_with(Name, '$APP-')].Name" --output text); do
	empty_bucket "$BUCKET"
	echo "Removing the bucket $BUCKET"
	aws s3api delete-bucket --bucket "$BUCKET" || true
done
for TABLE in $(aws dynamodb list-tables --region "$REGION" --query "TableNames[?starts_with(@, '$APP')]" --output text); do
	echo "Removing the table $TABLE"
	aws dynamodb delete-table --region "$REGION" --table-name "$TABLE" > /dev/null
done
for R in "$REGION" "$EDGE"; do
	for GROUP in $(aws logs describe-log-groups --region "$R" --query "logGroups[].logGroupName" --output text \
		| tr '\t' '\n' | grep -E "(^|/)$APP(-|$)" || true); do
		echo "Removing the log group $GROUP in $R"
		aws logs delete-log-group --region "$R" --log-group-name "$GROUP"
	done
done
for NAME in $(aws iam list-roles --query "Roles[?starts_with(RoleName, '$APP-')].RoleName" --output text); do
	echo "Removing the role $NAME"
	for POLICY in $(aws iam list-attached-role-policies --role-name "$NAME" --query "AttachedPolicies[].PolicyArn" --output text); do
		aws iam detach-role-policy --role-name "$NAME" --policy-arn "$POLICY"
	done
	for POLICY in $(aws iam list-role-policies --role-name "$NAME" --query "PolicyNames[]" --output text); do
		aws iam delete-role-policy --role-name "$NAME" --policy-name "$POLICY"
	done
	aws iam delete-role --role-name "$NAME"
done

echo
echo "Removed $APP. Its secrets in Parameter Store, and the role officebuild-investigate, which every"
echo "application in the account shares, are left as they are. Release it again from OfficeAssistant."
