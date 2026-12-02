---
status: "accepted"
date: 2026-12-02
decision-makers: David Conneely
---

# 38. How the documentation is organised

## Context and Problem Statement

The repository's documentation grew around an older doc-kit shape: `SPECIFICATION.md` indexed
`docs/spec/`, `PLAN.md` held the backlog, decisions lived in `docs/adr/`, and task notes lived in
`docs/tasks/`. The old map and templates no longer match the kit's current structure, and repeated
agent sessions need one map that matches the files on disk and one set of current record rules.

The structure comes from doc-kit v0.15.0. Its decision records give the reasons for each rule.

## Considered Options

- Adopt doc-kit's structure, preserving this repository's documented deviations.
- Keep the pre-0.5.0 structure and the old map, plan, specification and record rules.
- Adopt doc-kit and flatten the repository's custom structure into the kit's monorepo default.

## Decision Outcome

Chosen option: "Adopt doc-kit's structure, preserving this repository's documented deviations",
because repeated agent sessions need one map that matches the files on disk and one set of current
record rules, while the repository's three-module documentation and specification tree are recorded
in ADR-0032, its site coverage in ADR-0033, and its lockstep release model in ADR-0024.

Deviations from the kit:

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
  outside this structure and are not changed here.
- Neutral: the decision index is generated, so it must be regenerated when a record changes.

## Confirmation

`prek run doc-kit-check --all-files` passes, and the owner reviews the map and the ADR set.
