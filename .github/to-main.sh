#!/usr/bin/env bash
#
# Puts the commit checked out onto main, once CI passes on it. main takes only a
# commit CI passed on, and a release's own commits are new, so pushing them
# straight there is refused, after the release is already out.
#
# The commit goes on a branch of its own, where this starts CI, as a push by a
# workflow starts none. Should main have moved on meanwhile, it is merged in and
# tested again. The branch is removed once main has it.
#
# The same in OfficeCloud, OfficeAuthentication, OfficeTemplate and OfficeBuild.
#
# Usage: .github/to-main.sh <branch>
#
# Needs all of the history checked out, and gh signed in, with GH_TOKEN able to
# write contents and actions.

set -euo pipefail

BRANCH="$1"

for TRY in 1 2 3; do
	git fetch --quiet origin main
	git merge --quiet --no-edit origin/main
	COMMIT="$(git rev-parse HEAD)"
	git push --quiet --force origin "HEAD:refs/heads/$BRANCH"
	gh workflow run ci.yml --ref "$BRANCH"

	# The run takes a moment to be listed
	RUN=""
	for _ in $(seq 30); do
		RUN="$(gh run list --workflow ci.yml --branch "$BRANCH" --event workflow_dispatch --json databaseId,headSha \
			--jq "[.[] | select(.headSha == \"$COMMIT\")][0].databaseId // empty")"
		[[ -z "$RUN" ]] || break
		sleep 5
	done
	if [[ -z "$RUN" ]]; then
		echo "CI did not start on $BRANCH. Run this job again" >&2
		exit 1
	fi
	echo "Waiting for CI on $COMMIT, run $RUN"

	# At most 90 minutes. One failed look at GitHub is not CI failing
	RESULT=""
	for _ in $(seq 180); do
		RESULT="$(gh run view "$RUN" --json status,conclusion --jq 'select(.status == "completed").conclusion' || true)"
		[[ -z "$RESULT" ]] || break
		sleep 30
	done
	if [[ "$RESULT" != success ]]; then
		echo "CI on $BRANCH ended as ${RESULT:-still running}, so main is as it was. See run $RUN, fix main, then run this job again" >&2
		exit 1
	fi

	if git push origin HEAD:main; then
		git push --quiet origin --delete "$BRANCH"
		echo "main is now $COMMIT"
		exit 0
	fi
	git fetch --quiet origin main
	if git merge-base --is-ancestor origin/main HEAD; then
		echo "main refused $COMMIT, though CI passed on it. See its branch protection" >&2
		exit 1
	fi
	echo "main moved on meanwhile, so bringing that in, and testing again"
done
echo "main kept moving on. Run this job again" >&2
exit 1
