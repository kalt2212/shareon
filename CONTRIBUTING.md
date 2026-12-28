# Contributing to Shareon

Thanks for looking. Issues and pull requests get a first answer within one working day.

## Set up

You need JDK 17 and the Android SDK (API 36).

```bash
git clone https://github.com/kalt2212/shareon.git && cd shareon
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug
```

That is the same command CI runs. The tests that talk to a real SMB, SFTP, FTP, WebDAV or S3 server skip themselves when no server is listening on the local ports listed in the README. On macOS with File Sharing turned on, port 445 answers and the SMB tests fail with `AUTH_FAILED`: turn File Sharing off or run with `-Dsmb.test.enabled=false`.

## Pick something

- Issues labelled [`good first issue`](https://github.com/kalt2212/shareon/labels/good%20first%20issue) are small and self-contained.
- For anything bigger, open an issue first and say what you plan to do.

## Rules for a pull request

1. One issue per pull request, branched from `android`.
2. Write the test first. Protocol and parsing logic goes in `core` (plain Kotlin, no Android); screens and storage go in `app`.
3. Every user-facing text exists in Spanish and English.
4. Add a line under **Unreleased** in `CHANGELOG.md` when a user or an IT admin can notice the change.
5. Tests and lint pass with zero errors.

## Security gate

These rules apply to every merge into `android`, also where branch protection does not enforce them:

1. **Only the release manager merges, and only when both `security-gate` and `scanner-config-guard` are green.** `security-gate` aggregates tests and lint, gitleaks, OSV-Scanner, Semgrep and the tests of the approval control. `scanner-config-guard` runs with `pull_request_target` (always the `android` version, so a pull request cannot change it) and fails when any commit of a pull request touches the scanner configuration, a workflow, Dependabot, a Gradle build file (`*.gradle`, `*.gradle.kts`) or a `.gitattributes`, adds an inline suppression, or has a merge commit that changes a binary file. Identify the real checks by workflow and event: **"Security gate / security-gate (pull_request)"** and **"Scanner config guard / scanner-config-guard (pull_request_target)"**. A job with the same name in another workflow does not count: a new workflow in a pull request runs, and can create a fake green check, before the guard turns red. Do not merge on red or while either is still running.
2. **An open issue labelled `security-gate` blocks publishing.** `security-post-merge.yml` repeats gitleaks, OSV-Scanner and Semgrep on every push to `android` and every Monday, and opens or updates that issue when one fails. Do not tag, build or upload a release until `android` is green again and the issue is closed.
3. **Only a maintainer in `APPROVERS` approves scanner-config changes, per head SHA.** The guard accepts a change only when the latest commit status `security-config-approval` on the pull request's current head SHA is `success`, was created by an identity in `APPROVERS` (in `scanner-config-guard.yml`, today `kalt2212`), and that SHA is still the head when the guard runs. Anything else is denied: no approval, an approval for an older commit, a revoked approval (latest status `failure`, `error` or `pending`), another identity, or statuses that cannot be read. A new commit has no approval, so every push needs a new review. Dependabot pull requests that bump Gradle dependencies also change a build file, so they need the approval too. The `security-config-reviewed` label is only informative. See `.github/ci/README.md`.

   ```sh
   SHA=$(gh pr view <PR> --json headRefOid --jq .headRefOid)
   # Approve (after reviewing the diff up to $SHA):
   gh api "repos/kalt2212/shareon/statuses/$SHA" -f state=success \
     -f context=security-config-approval -f description="Reviewed <range>"
   # Revoke:
   gh api "repos/kalt2212/shareon/statuses/$SHA" -f state=failure \
     -f context=security-config-approval -f description="Revoked"
   ```

   A status does not trigger the guard. After approving or revoking, re-run the latest `Scanner config guard` run of the pull request (Actions → Re-run jobs). A re-run of an older run is denied, because its head SHA is no longer the pull request head.
4. An exception for a dependency advisory goes in `.github/ci/osv-scanner.toml` with the exact advisory ID, the reason, an expiry date at most 30 days ahead and a link to a GitHub issue.

### Known limitations

- **The pull request's own workflows run.** `security-gate` uses `pull_request`, so a pull request can change `security-gate.yml` or the scanners it calls and get a green `security-gate`. `scanner-config-guard` comes from `android` and turns red on any such change until a maintainer approves that exact SHA, so rule 1 still holds. What remains: the changed workflows run before anyone reviews them (see rule 1 on fake checks), and after a merge `security-post-merge.yml` uses the merged workflows. There are no repository secrets or environments today, and the default `GITHUB_TOKEN` is read-only. Keep it that way; signing or upload secrets would need protected environment secrets, which are not set up. On a public repository anyone can open a pull request from a fork, so its workflows also count as unreviewed code.
- **Author and approver can be the same account.** `kalt2212` is the only identity in `APPROVERS` and also opens pull requests. The guard proves that this account recorded an approval for that exact SHA, not that a second person reviewed it. No workflow has `statuses: write`, so CI cannot approve itself.
- **OSV-Scanner relies on Gradle from the pull request.** `dependency-scan.yml` builds the lockfiles with `./gradlew`, which runs the pull request's `gradlew`, `gradle/wrapper` and `*.gradle.kts`. A malicious pull request could hide dependencies from OSV. It is partly mitigated: the job fails when a runtime lockfile is empty, and changes to `*.gradle(.kts)` need a maintainer approval (rule 3). `gradlew`, `gradle/wrapper/` and `gradle.properties` are not watched by the guard; reviewers check them by hand.

## Secrets

Never commit `keystore/`, `oauth.properties`, `local.properties`, passwords or real host names. CI scans every pull request for secrets. If you leak one by mistake, say so at once so it can be revoked: deleting the commit is not enough.

## Releases

Maintainers cut versions and tags. Contributors do not create `v*` tags. A release is built only from an `android` commit whose security scans are green and with no open `security-gate` issue (see **Security gate**).
