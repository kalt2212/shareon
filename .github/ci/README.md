# Fixed scanner configuration for CI

The security scanners use only the configuration in this folder. They do not read
configuration that a pull request adds elsewhere.

| Scanner | Configuration used | What is ignored from the pull request |
|---|---|---|
| gitleaks (`secrets-scan.yml`) | `gitleaks.toml`: copy of `config/gitleaks.toml` from gitleaks v8.21.2, the version the workflow installs, with three changes (below) | `.gitleaks.toml` (`--config` is passed), `gitleaks:allow` comments (`--ignore-gitleaks-allow`) and any `.gitattributes` (deleted, and `.git/info/attributes` forces `* diff`, so `-diff`, `binary` or `diff=<driver>` cannot hide content). The reviewed false positives stay in `/.gitleaksignore`, which the guard watches. Merge commits are scanned too: `--log-opts="--all --full-history -m"`, because plain `git log -p` prints no diff for a merge, so a secret added only in a merge commit was missed. The `Self-test` step proves it on a synthetic merge (`tests/test-gitleaks-merge.sh`) |
| OSV-Scanner (`dependency-scan.yml`) | `osv-scanner.toml`: no exceptions | any other `osv-scanner.toml` (`--config` is passed) |
| Semgrep (`sast.yml`) | `semgrep/mobsfscan.yml`: copy of `p/mobsfscan` from the Semgrep registry (LGPL-3.0). The ten rules of `p/kotlin` are fetched on each run from `semgrep/semgrep-rules` at the commit fixed in `sast.yml` (see "Updating the Semgrep rules") | `.semgrepignore` files (deleted, and `semgrepignore` is copied to the root) and `nosemgrep` comments (`--disable-nosem`). `--max-target-bytes=0` removes the 1 MB limit, so no file is skipped for its size |

### Differences from the official gitleaks configuration

When gitleaks is updated, copy the new version and apply these three changes again:

1. The official file excludes `'''gitleaks\.toml'''` unanchored, that is, any path containing
   `gitleaks.toml` (for example `app/gitleaks.toml/Keys.kt`). Here it is
   `'''^\.github/ci/gitleaks\.toml$'''`.
2. The official file excludes `'''(.*?)(doc|docx|zip|xls|pdf|bin|...|gltf)$'''`, a suffix without
   a dot, so `secrets.v2` or `creds_bin` were skipped. Here it is `'''\.(doc|docx|...|gltf)$'''`.
3. The official global exception `'''(?i)^true|false|null$'''` anchors only `true` at the start
   and `null` at the end, so any secret that contained `false` was dropped. Here it is
   `'''(?i)^(?:true|false|null)$'''`.

### `semgrepignore`

Without a `.semgrepignore` at the root, Semgrep applies its default list, which skips `test/`,
`tests/`, `build/`, `vendor/` or `dist/` at any depth. `sast.yml` deletes the `.semgrepignore`
files of the pull request and copies `semgrepignore` to the root. It only excludes `/.git/`,
`/.gradle/`, the root, `app` and `core` build folders and the rules themselves. The test sources
are scanned on purpose. Their `ERROR` findings are printed in the job log (marked "test source,
reported, not blocking") and kept in the `semgrep-sarif` artifact, but only `ERROR` findings in
code that ships fail the job. Test sources are only `app/src/test*/`, `app/src/androidTest*/`,
`core/src/test*/` and `core/src/androidTest*/`, anchored to the module root, so a package `src.test`
under `src/main` still blocks. A build file could point a source set at `src/test`, so the guard
watches every `*.gradle(.kts)` file. Example: the TLS test
fixture `core/src/test/.../TlsFixtures.kt` sets a default hostname verifier (the strict OkHttp
one), which `android_kotlin_insecure_ssl` reports.

## Guard: `scanner-config-guard.yml`

A check of its own (`Scanner config guard / scanner-config-guard`), separate from `security-gate`.
It uses `pull_request_target`, so the version on `android` always runs and a pull request cannot
change it to pass. It runs no code from the pull request: it checks out the base, fetches the
head with `git fetch` and only reads it with `git log`. Permissions: `contents: read`,
`pull-requests: read` and `statuses: read`.

It fails when any commit of the pull request (not only the net diff, because gitleaks scans each
commit; merge commits with `--diff-merges=combined`):

- changes anything in this folder, any file in `.github/workflows/` (a new one too, which could
  fake a check) or `.github/dependabot.yml`. A rename counts by the old and the new path
  (`--no-renames`);
- adds a `.gitleaks.toml`, `.gitleaksignore`, `.semgrepignore`, `osv-scanner.toml` or
  `.gitattributes` anywhere, or a path containing `gitleaks.toml`;
- changes any Gradle build file (`*.gradle`, `*.gradle.kts`, `settings.gradle.kts` included): a
  `sourceSets { … srcDir(…) }` could ship code from a test folder. Dependabot updates of Gradle
  dependencies therefore need the approval too;
- has a merge commit whose combined diff shows a file as `Binary files … differ` (`--text` does not
  apply to combined diffs, so its lines could not be read);
- adds a line with `gitleaks:allow`, `nosemgrep` or `nosem` in any file except this README, the
  tests in `tests/`, `sast.yml`, `secrets-scan.yml` and `scanner-config-guard.yml`, which name
  those words. `git log` runs with `--text`, `--no-ext-diff` and `--no-textconv`, so a
  `.gitattributes` cannot hide the added lines.

It only passes with a maintainer approval for the exact current head SHA: a commit status
`security-config-approval` on that SHA. `scanner-approval.sh` decides and denies by default. It
only approves when:

1. the event SHA and the pull request's current head (read from the API when it runs) are the
   same full 40-character SHA;
2. the latest status of that context on that SHA is `success` (a later `failure`, `error` or
   `pending` revokes it);
3. it was created by an identity in `APPROVERS` (set in `scanner-config-guard.yml`).

Every status of that context must have `created_at` in the API format `YYYY-MM-DDTHH:MM:SSZ` and
an integer `id`; otherwise it denies, because the latest one cannot be told. A pull request
workflow could ask for `statuses: write` and create the status, but it would belong to
`github-actions[bot]`, which is not in `APPROVERS`: that author check is the protection.

A new commit has no approval. The `security-config-reviewed` label no longer approves anything;
the guard only shows it. How to approve, revoke and re-run the guard: CONTRIBUTING.md.

Tests: `bash .github/ci/tests/test-scanner-approval.sh` (approval decision, bash and jq only),
`bash .github/ci/tests/test-config-re.sh` (paths the guard watches) and
`bash .github/ci/tests/test-sast-test-re.sh` (paths Semgrep treats as tests). The `approval-tests`
job of `security-gate` runs them. `tests/test-gitleaks-merge.sh <gitleaks>` runs in
`secrets-scan.yml`, which installs gitleaks.

Because the base version runs, the guard does not run on the pull request that introduces it: a maintainer reviews that one by hand.

## Updating the Semgrep rules

The rules only change through a pull request, and the guard asks for a maintainer's approval.
`sast.yml` fails unless exactly 195 rules load (185 + 10); update that number with the rules.

**`mobsfscan.yml`** (185 rules, LGPL-3.0) is a copy, downloaded on 2026-12-05. To update it:

```sh
curl -sSfL "https://semgrep.dev/c/p/mobsfscan" -o .github/ci/semgrep/mobsfscan.yml
```

**`p/kotlin`** (10 rules) uses the Semgrep Rules License v1.0, which does not allow distributing
the rules. Do not commit them here. `sast.yml` checks out
[semgrep/semgrep-rules](https://github.com/semgrep/semgrep-rules) at a full commit SHA and uses
only the ten files it lists. To update them, review the changes to those files upstream and
change the SHA; compare the list with `https://semgrep.dev/c/p/kotlin`. If GitHub cannot serve
that commit, the job fails; it never scans with fewer rules.

The commit in use (2026-11-10) has the same ten rules as the copy of 2026-12-05 it replaces.
Upstream later raised the minimum RSA key of `weak-rsa` from 2048 to 3072 bits; that change is
not included.
