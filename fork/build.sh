#!/usr/bin/env bash
# Build the downstream HPI without publishing to the Jenkins update center.
set -euo pipefail
cd "$(dirname "$0")/.."
version=$(cat fork/VERSION)
if [[ ! "$version" =~ ^[0-9]+\.v[0-9a-f_]+-fork\.[1-9][0-9]*$ ]]; then
    echo "Invalid downstream version: $version" >&2
    exit 1
fi
base=${version%-fork.*}
if ! git show-ref --quiet --verify "refs/tags/$base"; then
    git fetch --no-tags https://github.com/jenkinsci/kubernetes-plugin.git \
        "refs/tags/$base:refs/tags/$base"
fi
git merge-base --is-ancestor "refs/tags/$base" HEAD || {
    echo "Fetch the upstream base tag $base and its history before building." >&2
    exit 1
}

export KUBECONFIG=/dev/null
mvn -B -ntp "-Dchangelist=$version" -Dkubernetes.request.retry.backoffLimit=0 \
    "-DforkCount=${FORK_COUNT:-2}" clean verify
python3 fork/check-hpi.py "$version" "$(git rev-parse HEAD)"
