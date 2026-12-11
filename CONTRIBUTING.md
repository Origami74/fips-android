# Contributing to FIPS for Android

<!-- markdownlint-disable MD013 -->

An Android app that runs one FIPS mesh node on the phone and shares it
with other apps. Top to bottom:

- **The app** (`android/app/`, Kotlin and Compose) — the screens, the
  foreground service that keeps the node running, the radios (LAN,
  Bluetooth LE, Wi-Fi Aware, USB), and the opt-in VPN.
- **The client library** (`android/client/`, Kotlin) — what other apps
  add to use the node.
- **The native core** (`rust/`) — the node's lifecycle and config, and
  the JNI bridges to the radios. `rust/fips-host/` hosts a FIPS node
  inside an app.
- **[fips](https://github.com/jmcorgan/fips)** — the mesh itself, a git
  dependency pinned by `rust/Cargo.lock`.

Much of the code is copied from [Myco](https://github.com/Origami74/myco);
[README.md](README.md) has the table of what came from where, and what
differs on purpose. Changes to the mesh protocol belong in fips.

Most non-trivial changes affect behavior that only shows up between real
devices: how phones find each other, which link carries the traffic, what
happens when one drops. The host tests are necessary but not sufficient
for that class of change.

## Quick start

```bash
git clone https://github.com/Origami74/fips-android.git
cd fips-android/rust && cargo test --workspace
cd ../android && ./gradlew assembleDebug
```

[README.md](README.md#build) lists what the build needs. On Linux the
host build also needs `libdbus-1-dev`, `libclang-dev` and `pkg-config`,
as fips itself does. `./gradlew installDebug` puts the app on a connected
phone.

## Choosing a branch to target

There is one long-lived branch. Branch off the latest **`main`**, open
your PR back into `main`, and keep it rebased so the diff stays
reviewable.

## Reporting bugs

Search [open issues](https://github.com/Origami74/fips-android/issues)
before filing a new one. Please include:

- **App version**, or the commit you built.
- **Android version and device model**, for every device involved, and
  what the other end runs (this app, Myco, fips on Linux or macOS, ...).
- **Which ways to connect were switched on**, and which one you expected
  to carry the link.
- **What you expected to happen**, and **what actually happened**.
- **Reproduction steps** — minimal and deterministic if you can.
- **Evidence** — `adb logcat` excerpts; the core logs under the tag
  `fips`. Logs can hold npubs and network addresses: read them before
  posting.

One issue per bug, even if you suspect a shared root cause.

## Submitting pull requests

### Scope discipline

Every PR should make one logical change. The reviewer should be able
to read the whole diff and trace every line back to the PR's stated
purpose.

- No drive-by reformatting of unrelated files.
- No unrelated refactors folded into a bug fix or a feature PR.
- No "while I was in there" cleanups in files outside the change's
  natural footprint. Send them as separate PRs; they'll usually land
  faster on their own.
- Pre-existing lint warnings in files you didn't touch are not yours
  to fix in this PR.

### Required before opening any PR

Run the checks for what you touched and confirm they pass. CI runs the
same ones.

Rust:

```bash
cd rust
cargo fmt --all --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked
```

Android:

```bash
cd android
./gradlew :app:testDebugUnitTest :client:testDebugUnitTest :app:assembleDebug
```

The JNI bridges (`rust/src/*_jni.rs`, `jni_abi.rs`) compile only for
Android, so a change there needs the Android build even if it is all Rust.

If you changed what Rust calls in Kotlin by name, also run
`./gradlew :app:minifyReleaseWithR8` and check `proguard-rules.pro`: R8
renames what it isn't told to keep, and only the release build breaks.

### Test on devices

A change to a radio, the service or the VPN needs a run on real devices
before it lands. Say in the PR which devices, what you did and what you
saw. If you couldn't, say that instead.

Think through every kind of link the change can reach, in both
directions, not only the one you are fixing: Android with Android, Linux,
macOS and iOS, and this app with Myco.

### Self-review against the project review checklist

The 13-criteria checklist the maintainer runs on every incoming PR is
[PR-REVIEW.md](PR-REVIEW.md). Run your own change through it before
opening, or hand it to your coding agent with "review my branch against
this checklist". This is the first thing the maintainer does on any
submission, so running it yourself saves a review round trip.

### Additional requirements for feature PRs

- **Test coverage where practical**: a Rust test for core logic, a Kotlin
  unit test for logic that can stand apart from Android.
- **Documentation updated alongside the code**: [README.md](README.md)
  for what users or other apps see, and a [CHANGELOG.md](CHANGELOG.md)
  entry under `[Unreleased]`.

### Additional requirements for bug-fix PRs

- **A regression test** where practical. If one isn't tractable (some
  bugs only surface between two devices or under timing that's hard to
  encode), say so in the PR with a one-paragraph explanation.
- **Commit message references the bug**: the symptom, the root cause in
  one sentence, and the fix shape.
- **A [CHANGELOG.md](CHANGELOG.md) entry** under `[Unreleased]`, if the
  bug was in a release.

### Merge mechanics

Keep your branch a clean set of commits: squash "WIP", "fix typo" and
"address review" commits, so the history on `main` stays bisectable.

## AI coding assistant policy

Use of AI coding assistants (Claude Code, Copilot, Cursor, Aider, and
similar) in preparing a contribution is welcome. These tools are
force multipliers and we have no objection in principle to their use
in writing code, tests, documentation, or PR descriptions. Leave
their attribution out of commit messages and PR descriptions
(`Co-Authored-By: Claude`, `Generated with Claude Code`, and similar).

What we require is that the contributor does a thorough manual review
and editorial pass over the output before submission. Concretely:

- Verify that the code does what it claims, not just that it
  compiles.
- Verify that any tests the agent wrote actually test something
  useful, not just that they pass.
- Verify that any documentation matches the behavior.
- Spot-check the diff for nothing-surprising: no unrelated files
  modified, no fabricated APIs, no references to symbols that don't
  exist, no version bumps you didn't intend, no churn outside the
  change's natural footprint.
- Be ready to discuss the design choices in the PR as if you wrote
  every line, because for the purposes of accountability you did.

The coding agent is a tool. The contributor is the author of record
and is accountable for whatever they submit. PRs are reviewed on
what they contain, not on who or what wrote them.

**Review effort scales with submission effort.** A submission that
shows signs of being unreviewed agent output — irrelevant edits
scattered across the tree, hallucinated function names, mismatched
test/behavior pairs, fabricated API references, ChatGPT-style summary
prose in comments — will receive an AI-coding-agent reply in turn,
without human review. If you want a human reviewer's attention, do
the editorial pass yourself first.

Repeated submissions of unreviewed AI output will result in the
contributor being asked to step back and may result in account
restrictions.

## Cutting a release

For the maintainer. Versions follow
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

1. In [CHANGELOG.md](CHANGELOG.md), move `[Unreleased]` into
   `[X.Y.Z] - YYYY-MM-DD` and leave an empty `[Unreleased]` above it.
2. Rewrite [RELEASE-NOTES.md](RELEASE-NOTES.md) for people who use the
   app. Its first line must name the tag (`# FIPS for Android vX.Y.Z`),
   or the release page gets generated notes instead. Set the date.
3. Commit as `chore: vX.Y.Z release prep` and wait for CI on `main`.
4. Tag and push: `git tag -a vX.Y.Z -m "FIPS for Android vX.Y.Z"`, then
   `git push origin vX.Y.Z`.

The Release workflow takes the version from the tag, builds and signs the
APK, and publishes it on GitHub. It refuses to publish without the signing
secrets. To try the build without publishing, run the workflow by hand.

## Where the conversation happens

- **GitHub issues** — bugs, feature requests and design discussions.
- **GitHub PRs** — discussion of a change in flight, on the diff.

## Further reading

- [PR-REVIEW.md](PR-REVIEW.md) — the PR review checklist.
- [README.md](README.md) — what the app does, its layout and its build.
- [CHANGELOG.md](CHANGELOG.md) — what changed in each release.
