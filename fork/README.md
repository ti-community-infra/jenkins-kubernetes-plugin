# PingCAP Kubernetes plugin distribution

Maintain this distribution on [release-pingcap](https://github.com/ti-community-infra/jenkins-kubernetes-plugin/tree/release-pingcap).
Target that branch for downstream changes. Keep upstream contributions on separate topic branches.

## Patch inventory

| First downstream version | Upstream base | Changes |
| --- | --- | --- |
| `4568.v451eb_61b_83ea_-fork.1` | [4568.v451eb_61b_83ea_](https://github.com/jenkinsci/kubernetes-plugin/releases/tag/4568.v451eb_61b_83ea_) | [PR 2925](https://github.com/jenkinsci/kubernetes-plugin/pull/2925) fixes provisioning reservations after restart, failed plans and delayed callbacks. |

The 4437 retry labels and experimental retry logging belong to the older fork line.
This branch starts from upstream 4568. Deployments relying on those labels need a separate compatibility review.

## Build and release

1. Use JDK 21, Maven, Python 3 and a full clone. The build fetches the exact upstream base tag if it is missing.
2. Set `fork/VERSION` to the upstream tag followed by `-fork.N`. Increment N for each new release on the same base. Never reuse a published version.
3. Run `./fork/build.sh` from a clean checkout. It runs Maven verification and checks the plugin identity and embedded version. Cluster tests require a separate disposable Kubernetes environment. Follow the upstream test instructions before rollout.
4. Push or merge into `release-pingcap`. The read-only GitHub workflow builds the HPI and SHA-256 checksum on pushes and pull requests. Check the run for the precise release commit.
5. From that commit, prepare a draft with the verified assets. Review the release notes, checksums and target SHA, then publish after approval.

```bash
version=$(cat fork/VERSION)
(cd target && shasum -a 256 -c kubernetes.hpi.sha256)
gh release create "$version" --repo ti-community-infra/jenkins-kubernetes-plugin \
  --target "$(git rev-parse HEAD)" --draft --title "$version" \
  --notes-file /path/to/release-notes.md target/kubernetes.hpi target/kubernetes.hpi.sha256
```

For each upstream upgrade, merge the next stable upstream tag into a topic branch based on `release-pingcap`.
Review each downstream patch against the new upstream implementation, resolve overlaps and keep the regression tests.
Reset N to 1 for the new base, update this inventory and submit a pull request to `release-pingcap`.
Keep old tags and assets available for rollback. Release publication and Jenkins deployment are separate operations.
