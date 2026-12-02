---
status: "accepted"
date: 2026-12-02
decision-makers: David Conneely
---

# 39. How the documentation is organised

## Context and Problem Statement

The repository adopted doc-kit at v0.14.3 under ADR-0038. doc-kit v0.15.0 changes how an adopter
takes a later release: the kit's
[re-adoption record](https://github.com/dconneely/doc-kit/blob/v0.15.0/docs/decisions/0017-how-an-adopter-takes-a-later-release.md)
replaces the incremental update procedure with a full re-adoption, and the release also updates the
decisions index generator and moves the structure check to v0.15.0. The repository's documentation
content and its existing decision records are unchanged; this record decides the structure's
release.

The structure comes from doc-kit v0.15.0. Its decision records, which give the reasons for each
rule, are at `https://github.com/dconneely/doc-kit/tree/v0.15.0/docs/decisions`.

## Considered Options

- Re-adopt doc-kit's structure from scratch at v0.15.0, as that record requires.
- Update the v0.14.3 structure incrementally, as the superseded update procedure did.
- Keep the v0.14.3 structure and take no later release.

## Decision Outcome

Chosen option: "Re-adopt doc-kit's structure from scratch at v0.15.0", because that record makes the
adoption procedure the upgrade mechanism, and a fresh run leaves the repository as close to a first
adoption as its existing content allows.

This record follows ADR-0038, which adopted v0.14.3. Earlier records are kept as written; ADR-0038
is deprecated only when the owner accepts this record.

Deviations from the kit, carried over from ADR-0038 because they still hold:

- Documentation stays consolidated at the repository root for the three Gradle modules, rather than
  split per module (ADR-0032).
- The specification stays a tree at `docs/spec/`, indexed by `docs/spec/README.md`, with one member
  per subproject (ADR-0032).
- The separate `identigon.github.io` repository (ADR-0034) keeps its decisions and backlog here
  (ADR-0033), and its `README.md` and `AGENTS.md` are named by the sibling paths
  `../identigon.github.io/README.md` and `../identigon.github.io/AGENTS.md`.
- The changelog keeps its per-subproject entry tags and its pre-lockstep, project-prefixed version
  sections.
- The plan stays one ranked file, deliberately above the kit's rough 20-30 issue-tracker threshold;
  the single ranked list is the point.
- Existing record titles name their answers rather than their questions; they are kept unchanged.
- Historical provenance HTML comments in records are kept and citation-corrected; they are not
  removed as the template's guidance comments are.

### Consequences

- Good, because every fact has one home, and `DOC-MAP.md` says which.
- Good, because the map's content, mutability and audience values are a closed set, so
  near-duplicates cannot drift in.
- Good, because accepted records are current answers that can be amended, rather than immutable
  documents that force a second record for every correction.
- Good, because the paths match doc-kit's, so its checker and index generator apply directly.
- Bad, because the map must name every documentation file, and someone has to keep it so.
- Bad, because the sibling `identigon.github.io` repository's `README.md` and `AGENTS.md` are
  outside this adoption and are not changed here.
- Bad, because each re-adoption adds a deprecated adoption record.
- Neutral: the decision index is generated, so it must be regenerated when a record changes.

## Confirmation

`prek run doc-kit-check --all-files` passes, and the owner reviews the map and the ADR set.
