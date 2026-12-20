---
title: 'The tag trigger is a glob, and a revert releases nothing'
date: 2026-12-18
status: accepted
tags: ['release', 'ci', 'semver', 'tooling']
issue: '#3674'
---

# The tag trigger is a glob, and a revert releases nothing

## Context

Two defects of the release pipeline survived the migration to one architecture
(semantic-release owns the version, CI owns the verdict, `release.yml` owns
the build and the publication), and both of them are places where the
pipeline said one thing and behaved like another.

**The tag trigger was written as a regular expression.**
`.github/workflows/release.yml` listened for
`on: push: tags: ["v[0-9]+.[0-9]+.[0-9]+*"]`. GitHub matches the tags of a
push trigger with *filter patterns*, not with regular expressions: `*` is a
glob wildcard and `+` has a meaning of its own there, so a pattern that
reads like a regular expression is a pattern whose meaning cannot be checked
by reading it. Whether the old pattern happened to match `v1.2.3` is not the
question worth arguing about: the question is whether the pattern can be
read, and it could not.

**The release rules did not say what they meant.** The policy is `feat` →
minor, `fix`/`perf` → patch, `BREAKING CHANGE:` → major, everything else →
no release. The custom `releaseRules` of `.releaserc.json` listed the
first three, but custom rules do not replace the built-in rules of
`@semantic-release/commit-analyzer`: the analyzer consults the custom rules
first and falls back to its built-in ones when no custom rule matched. The
built-in rules know a revert as a patch release — and a revert is not
matched by any of the custom rules. The measured behaviour: a revert of an
already released commit produced `0.1.1`, a patch release, in a real dry
run of the installed `semantic-release` 25.0.9.

The fallback is not a bug of the analyzer: it is what makes the plugin
useful for everybody who does not enumerate every type. It is a contract of
the *configuration*: a policy that says "everything else releases nothing"
has to say it explicitly, because the tool will not say it for us.

## Idea

Let the trigger say what it can, and let the one script that owns the shape
of a version decide the shape. Let the policy enumerate everything it
promises, including the categories it excludes.

## Decision

1. **The tag trigger is a wide glob: `tags: ["v*"]`.** It covers every tag
   semantic-release creates — `v1.2.3` and `v1.2.3-rc.1` alike — and it
   reads like what it is. The shape of the version stays where it was:
   `scripts/release/release-versions.sh` refuses everything that is not a
   strict SemVer 2.0.0 version, in the `meta` job, which every build and
   every publication needs. A tag that is not a version stops the run before
   a build starts, so the wider trigger cannot publish a version that was
   never earned.
2. **A revert releases nothing, and the rule says so.**
   `{ "revert": true, "release": false }` is the last rule of
   `.releaserc.json`. It is about the *revert*, not about the *type*
   `revert`: git writes `Revert "feat(notes): add the thing"`, which has no
   type of its own, and a rule about the type would not cover it. It is the
   last rule so that it cannot lower what the rules above it decided.
3. **Breaking changes keep their meaning.** A rule that matches with
   `release: false` is a decision, not a silence: the analyzer does not fall
   back to its built-in rules any more, and a revert that carries a
   `BREAKING CHANGE:` footer is still a major release — it removes a public
   contract. The built-in handling of breaking changes is not disabled.
4. **The grammar is not touched.** The rules of the release stay the rules of
   the existing commitlint and of the existing `.releaserc.json`. There is
   no second analyzer and no second source of the policy.

## Rationale

The trigger was wrong in a way that is invisible: a pattern that reads like a
regular expression invites the reader to check it as one, and a check of it
as one proves nothing about GitHub. A wide glob has one property that can be
checked — it matches every tag of the form `v${version}` — and the version
it carries is checked where the version is understood, by the script that
already rejects `1.2.3-`, `1.2.3-rc..1` and build metadata. The cost of the
wider trigger is a run that starts and stops in `meta` for a tag that is not
a version; the cost of the narrow one was a trigger whose meaning nobody
could state.

The revert rule is the same argument from the other side. The analyzer's
fallback is a good default and a bad policy: "a commit that no rule matched
is a patch release" is a rule, and the policy of this repository is the
opposite of it. A rule with `release: false` is how a policy says "this one
is not a release" in the language of the tool, and the fact that it also
stops the fallback is the mechanism, not an accident.

The exclusion is written about the revert and not about the type, because the
two shapes of a revert are different commits: `revert: undo the thing`
carries the type `revert`, and `Revert "feat(notes): add the thing"` — the
shape git itself writes — carries no type at all. A rule that covered only
the first would have left the second to the built-in patch rule, and the
defect would have looked fixed.

## Consequences

- `.github/workflows/release.yml` listens for `v*` tags. A tag that is not
  a strict SemVer 2.0.0 version fails the `meta` job and nothing else
  runs.
- `.releaserc.json` excludes a revert from the release. `feat`, `fix`,
  `perf` and breaking changes keep their releases, and `docs`, `chore`,
  `refactor` and `test` keep releasing nothing.
- The regression tests are behavioural, not textual:
  `scripts/tests/test_release_policy.py` runs the installed
  `semantic-release` over fixture repositories and observes the version it
  decides on. The module that refused a tag trigger that is not a glob of the
  allowed shape, and ran `scripts/release/release-versions.sh` to show that an
  invalid version is refused before a build, was removed in PR #3674 — those
  two checks are no longer automated.
- The limitation stays written down: no test pushes a tag to GitHub, so the
  matching of the trigger is proved against the documented semantics of the
  filter patterns, not against a live run.

## Links

- Issue #3674
- `docs/how-to/release.md` — the policy table and the tag ruleset
- `docs/decisions/2026-12-16-semantic-release-owns-the-version-tag-and-notes.md`
- `docs/decisions/2026-12-17-the-production-release-stays-blocked-until-the-tag-baseline-is-audited.md`
- `.github/workflows/release.yml`, `.releaserc.json`,
  `scripts/release/release-versions.sh`
