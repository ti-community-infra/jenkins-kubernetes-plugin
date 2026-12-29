# Ti Community Kubernetes plugin distribution

Maintain this distribution on [release/ti-community](https://github.com/ti-community-infra/jenkins-kubernetes-plugin/tree/release/ti-community).
Target that branch for downstream changes. Keep upstream contributions on separate topic branches.

## Patch inventory

| First downstream version | Upstream base | Changes |
| --- | --- | --- |
| `4568.v451eb_61b_83ea_-fork.1` | [4568.v451eb_61b_83ea_](https://github.com/jenkinsci/kubernetes-plugin/releases/tag/4568.v451eb_61b_83ea_) | [PR 2925](https://github.com/jenkinsci/kubernetes-plugin/pull/2925) fixes provisioning reservations after restart, failed plans and delayed callbacks. |
| `4568.v451eb_61b_83ea_-fork.2` | Same base | Restores [the 4437 retry metadata](https://github.com/ti-community-infra/jenkins-kubernetes-plugin/pull/1) with Pipeline attempt tracking. Includes all fork.1 fixes. |

## Retry behavior

A replacement pod created by Declarative Kubernetes `retries` or by Scripted
`podTemplate { retry { node(POD_LABEL) { … } } }` gets the label
`kubernetes.jenkins.io/retry=true` and the annotation
`kubernetes.jenkins.io/retry-attempt` (1 for the first retry, 2 for the next).
The controller reads the Pipeline retry bodies before queuing the node and saves the
attempt with the dynamic template. A new agent snapshots this value. Multiple provisioning
requests within one attempt, including capacity retries, do not advance the number.

Use separate dynamic templates with unique labels for independently retried parallel branches.
One shared template cannot distinguish sibling requests for the same label, so branch-local
retries below a shared parallel block do not promote siblings to on-demand capacity.
Static templates, a retry outside the template, and allocation without a Pipeline retry are unmarked.

## Historical releases and upstream tracking

The three 4437 tags point to the original master commit `d64141124d8f`.
The 4437 fork.2 HPI inlined the Declarative retry body. The 4568 regression test
removes a running agent and verifies that the same stage runs on the replacement agent
with the upstream script. The 4437 fork.3 diagnostic logging was experimental and stays excluded.
Use the original release assets for historical comparisons. Never recreate or move their tags.

Keep `master` identical to `jenkinsci/kubernetes-plugin:master`. With the fork as
`origin` and jenkinsci as `upstream`, run the following to fast-forward the mirror.
If the push is rejected, inspect the divergence before proceeding.

```bash
git fetch --no-tags upstream refs/heads/master:refs/remotes/upstream/master
git push origin refs/remotes/upstream/master:refs/heads/master
```

## Build and release

1. Use JDK 21, Maven, Python 3 and a full clone. The build fetches the exact upstream base tag if it is missing.
2. Set `fork/VERSION` to the upstream tag followed by `-fork.N`. Increment N for each new release on the same base. Never reuse a published version.
3. Run `./fork/build.sh` from a clean checkout. It runs Maven verification and checks the plugin identity and embedded version. Cluster tests require a separate disposable Kubernetes environment. Follow the upstream test instructions before rollout.
4. Push or merge into `release/ti-community`. The read-only GitHub workflow builds the HPI and SHA-256 checksum on pushes and pull requests. Check the run for the precise release commit.
5. From that commit, prepare a draft with the verified assets. Review the release notes, checksums and target SHA, then publish after approval.

```bash
version=$(cat fork/VERSION)
(cd target && shasum -a 256 -c kubernetes.hpi.sha256)
gh release create "$version" --repo ti-community-infra/jenkins-kubernetes-plugin \
  --target "$(git rev-parse HEAD)" --draft --title "$version" \
  --notes-file /path/to/release-notes.md target/kubernetes.hpi target/kubernetes.hpi.sha256
```

For each upstream upgrade, merge the next stable upstream tag into a topic branch based on `release/ti-community`.
Review each downstream patch against the new upstream implementation, resolve overlaps and keep the regression tests.
Reset N to 1 for the new base, update this inventory and submit a pull request to `release/ti-community`.
Keep old tags and assets available for rollback. Release publication and Jenkins deployment are separate operations.
