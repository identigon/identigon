# Documentation map

What each document in this project is for, who reads it, how long it lives, and **where a given fact
belongs**. Start here when you have something to write down and are not sure which file it goes in.

## Where does it go?

The kind of sentence you are writing usually settles it:

| If you are writing...                                  | It belongs in                                                     |
| ------------------------------------------------------ | ----------------------------------------------------------------- |
| "the system does X"                                    | the specification                                                 |
| "X is out of scope"                                    | the specification's scope                                         |
| "we chose X because Y"                                 | an ADR                                                            |
| "X used to be Y, now it is Z"                          | the changelog                                                     |
| "we should do X", or "X is worth doing once Y is true" | the plan, naming any trigger Y                                    |
| "X is deliberately not tested"                         | `docs/testing.md`                                                 |
| "source A says X, and I checked"                       | a research note                                                   |
| "this code is like this because..."                    | a comment beside it, or an ADR it names if the reason spans files |
| "this code used to..."                                 | the commit message, never a comment                               |
| "this code should also..."                             | the plan; a `TODO` names the entry                                |
| "an agent working here needs to know X"                | `AGENTS.md` if routing or a hazard, else the fact's own document  |
| "this is how each document is used"                    | this file                                                         |

The specification is a set, not a file: `docs/spec/README.md` indexes `docs/spec/`, one member per
subproject. This repository has three Gradle modules, each independently usable, but documentation
is consolidated at the repository root rather than split per module - see
`docs/decisions/0032-consolidate-documentation-at-repository-root.md`.

**This map also covers `identigon.github.io`**, the separate repository holding the project's public
site - its decisions live in `docs/decisions/` here and its backlog in `docs/plan/README.md` here
(tagged `identigon.github.io`), rather than in a second, separate doc-kit instance of its own. See
`docs/decisions/0033-extend-documentation-coverage-to-identigon-github-io.md`. That repository keeps
only its own `README.md` (orientation) and `AGENTS.md` (site-specific operational hazards - custom
domain, build/deploy); both route here for everything else, at the sibling paths
`../identigon.github.io/README.md` and `../identigon.github.io/AGENTS.md`.

## Layout

```text
DOC-MAP.md               this file - the map
README.md                orientation, one screen, links outward
AGENTS.md                orientation for coding agents - routes here
CHANGELOG.md             what shipped
docs/
  spec/
    README.md            the specification index
    alterego.md          the pseudonymisation library's contract
    incognito.md         the database-cloning/anonymisation engine's contract
    effigies.md          the authoring/orchestration CLI's contract
  plan/
    README.md            single ranked backlog, items tagged bug/debt/feature/docs
    *.md                 optional: per-entry plan notes
    0000-template.md     optional: plan-note template
  decisions/
    README.md            optional: index of decision records, generated
    *.md                 decisions, numbered, accepted only by the owner
  research/
    *.md                 sourced findings with confidence levels, numbered monorepo-wide
  testing.md             test strategy for all three subprojects, and what isn't covered
alterego/README.md       module orientation, links outward to the root docs/ above
incognito/README.md      module orientation, links outward to the root docs/ above
effigies/README.md       module orientation, links outward to the root docs/ above
quickstart/README.md     walkthrough for the quickstart worked example
alterego/tools/data-cache/SOURCES.md   provenance of cached upstream dictionary source data
incognito/src/test/resources/benchmarks/SOURCES.md  provenance/licensing of vendored benchmarks
.agents/skills/identigon-policy-author/SKILL.md  the agent skill the project ships to users
../identigon.github.io/README.md   separate repository - orientation, an alias pointing back here
../identigon.github.io/AGENTS.md   separate repository - site-specific hazards, routes here
```

A directory's index, if it has one, is its `README.md`. A `docs/name.md` that outgrows one file
moves to `docs/name/README.md`, with its parts beside it and every link to it fixed in the same
commit; `docs/name.md` never sits beside `docs/name/`. The specification is the usual case: its
members can be machine-readable - schemas, interface definitions - and each gets its own row below.

## Artefacts

| Artefact                                             | Purpose                                                                                                                                                                         | Content     | Mutability         | Audience                     |
| ---------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------- | ------------------ | ---------------------------- |
| `DOC-MAP.md`                                         | This map: what each document is for, and where a fact belongs                                                                                                                   | routing     | rewritten in place | contributor                  |
| `README.md`                                          | Orients a newcomer in one screen, and links outward                                                                                                                             | orientation | rewritten in place | owner, contributor, consumer |
| `AGENTS.md`                                          | **Loaded every session**. Behavioural rules for coding agents: build and test, hard invariants, code style and Git rules, plus the routing into this map. Facts live in the map | routing     | rewritten in place | contributor (agents)         |
| `docs/spec/README.md`                                | The specification index: scope and the three members below. Holds no behaviour directly                                                                                         | behaviour   | rewritten in place | consumer, contributor        |
| `docs/spec/alterego.md`                              | `alterego`'s full behavioural contract, including the normative Appendix A                                                                                                      | behaviour   | rewritten in place | consumer, contributor        |
| `docs/spec/incognito.md`                             | `incognito`'s full behavioural contract, including the §7.3 invariants                                                                                                          | behaviour   | rewritten in place | consumer, contributor        |
| `docs/spec/effigies.md`                              | `effigies`'s full behavioural contract                                                                                                                                          | behaviour   | rewritten in place | consumer, contributor        |
| `CHANGELOG.md`                                       | What shipped that users can see, across the whole monorepo. **Real standard:** Keep a Changelog, entries tagged by subproject                                                   | history     | append-only        | consumer                     |
| `docs/plan/README.md`                                | Single ranked backlog. No standard; entries may carry a `Project` tag                                                                                                           | intent      | volatile           | owner, contributor           |
| `docs/decisions/README.md`                           | Index of decision records, generated by `tools/doc-kit-index-decisions.sh`. Only `accepted` records bind. Optional                                                              | index       | generated          | owner, contributor           |
| `docs/decisions/*.md`                                | Why a decision was made, for any subproject or for `identigon.github.io`. **Real convention:** MADR minimal template, rules in `0000-template.md`                               | rationale   | amendable          | owner, contributor           |
| `docs/research/*.md`                                 | Sourced findings behind a spec guarantee, with an explicit confidence level; numbered monorepo-wide, like `docs/decisions/`. **No standard**                                    | finding     | rewritten in place | contributor                  |
| `docs/testing.md`                                    | Test strategy for all three subprojects, and what is deliberately not covered                                                                                                   | coverage    | rewritten in place | contributor                  |
| `docs/plan/*.md`                                     | Working notes for one backlog item, prefixed with the subproject name when subproject-specific. Optional                                                                        | intent      | disposable         | contributor                  |
| `docs/plan/0000-template.md`                         | **Template.** Plan-note template. Optional                                                                                                                                      | template    | rewritten in place | contributor                  |
| `alterego/tools/data-cache/SOURCES.md`               | Provenance of cached upstream data used by the dictionary-curation tooling                                                                                                      | source      | append-only        | contributor                  |
| `quickstart/README.md`                               | Step-by-step walkthrough for the quickstart worked example                                                                                                                      | procedure   | rewritten in place | consumer, contributor        |
| `incognito/src/test/resources/benchmarks/SOURCES.md` | Provenance and licensing of the vendored benchmark-fixture schemas/datasets                                                                                                     | source      | append-only        | contributor                  |
| `.agents/skills/identigon-policy-author/SKILL.md`    | **Product**. The agent skill that helps a user classify a scaffolded policy, shipped with the project (see `effigies/README.md`); step-by-step procedure for the agent          | procedure   | rewritten in place | consumer, contributor        |
| `alterego/README.md`                                 | **Alias** of `README.md` - same purpose, scoped to this subproject                                                                                                              | orientation | rewritten in place | owner, contributor, consumer |
| `incognito/README.md`                                | **Alias** of `README.md` - same purpose, scoped to this subproject                                                                                                              | orientation | rewritten in place | owner, contributor, consumer |
| `effigies/README.md`                                 | **Alias** of `README.md` - same purpose, scoped to this subproject                                                                                                              | orientation | rewritten in place | owner, contributor, consumer |
| `../identigon.github.io/README.md`                   | **Alias** of `README.md` - same purpose, for the separate site repository                                                                                                       | orientation | rewritten in place | owner, contributor, consumer |
| `../identigon.github.io/AGENTS.md`                   | Agent hazards specific to that repository (custom domain, build/deploy, Action pinning); routes here for decisions and backlog                                                  | routing     | rewritten in place | contributor (agents)         |

## Property values

The closed sets used in the artefacts table:

| Property   | Values                                                                                                                                                                               |
| ---------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Content    | `routing`, `orientation`, `behaviour`, `deviation`, `rationale`, `intent`, `history`, `finding`, `vocabulary`, `procedure`, `coverage`, `index`, `source`, `template`, `instruction` |
| Mutability | `rewritten in place`, `amendable`, `append-only`, `volatile`, `disposable`, `generated`                                                                                              |
| Audience   | one or more of `owner`, `contributor`, `consumer`, `end-user`, `operator`                                                                                                            |

## Lifecycle

| Artefact                                             | Created when                           | Removed / closed when                                            |
| ---------------------------------------------------- | -------------------------------------- | ---------------------------------------------------------------- |
| `DOC-MAP.md`                                         | the structure is first agreed          | never - revised when an artefact is added, removed or repurposed |
| `README.md`                                          | project starts                         | never                                                            |
| `AGENTS.md`                                          | agents began working in the repository | never                                                            |
| `docs/spec/README.md`                                | behaviour is decided                   | never - edited forever                                           |
| `docs/spec/alterego.md`                              | behaviour is decided                   | never - edited forever                                           |
| `docs/spec/incognito.md`                             | behaviour is decided                   | never - edited forever                                           |
| `docs/spec/effigies.md`                              | behaviour is decided                   | never - edited forever                                           |
| `CHANGELOG.md` entry                                 | with each user-visible change          | never                                                            |
| `docs/plan/README.md` entry                          | idea occurs - one paragraph, no design | **deleted** when done, not struck through                        |
| `docs/decisions/README.md`                           | first decision is recorded             | never                                                            |
| `docs/decisions/*.md`                                | a choice a newcomer would question     | deprecated or deleted, with the owner's permission               |
| `docs/research/*.md`                                 | a question is investigated             | never - confidence gets revised                                  |
| `docs/testing.md`                                    | the second test approach appears       | never                                                            |
| `docs/plan/*.md`                                     | work begins on an entry                | work completes                                                   |
| `docs/plan/0000-template.md`                         | plan notes are first kept              | when plan notes are no longer kept                               |
| `alterego/tools/data-cache/SOURCES.md`               | the data cache is populated            | never                                                            |
| `quickstart/README.md`                               | the example is created                 | never                                                            |
| `incognito/src/test/resources/benchmarks/SOURCES.md` | a benchmark fixture is vendored        | never                                                            |
| `.agents/skills/identigon-policy-author/SKILL.md`    | the skill is written                   | the skill is retired                                             |
| `alterego/README.md`                                 | the module is created                  | never                                                            |
| `incognito/README.md`                                | the module is created                  | never                                                            |
| `effigies/README.md`                                 | the module is created                  | never                                                            |
| `../identigon.github.io/README.md`                   | the site repository is created         | never                                                            |
| `../identigon.github.io/AGENTS.md`                   | the site repository is created         | never                                                            |

## Flow

A change moves through the documents in this order:

`docs/plan/README.md` entry -> (optional `docs/plan/` note) -> **ADR** if a real choice was made ->
regenerate **`docs/decisions/README.md`** if kept -> **`docs/spec/README.md`** or its member updated
in present tense -> **`CHANGELOG.md`** line if user-visible -> `docs/plan/README.md` entry
**deleted**.

Most changes skip the ADR and the plan note. Nothing skips the deletion.

## Rules

1. **Facts have one home.** A table, a list of more than three values, or a process of three or more
   steps should appear once; short instructional copies and template/instance pairs may repeat.
2. **Prose links to a machine-readable contract and never restates it.** It covers only what the
   contract cannot express: rationale, invariants, units, ownership, policy.
3. **A generated view is never hand-edited.** It carries a header naming what generates it, and
   regenerating it produces no diff. An ordered, immutable-once-applied sequence - migrations - is
   changelog-shaped; the specification is the current shape.
4. **Write the least that is true.** No history or account of how you got there, in documents or
   code comments.
5. **Code names the record, not the reverse.** A comment beside constrained code names the ADR or
   quirk that governs it. A document names code only where it must, as a quirk does; the reference
   goes stale.
6. **Cite a decision record as `ADR-NNNN`**, and another repository's record by a link. A citation
   says as little about the record as it can, and is fixed in the same commit as a change to the
   record that makes it untrue.

## Deliberately not here

Absent on purpose, so that adding any of them later is a decision rather than a drift. Each entry
says where its facts go meanwhile, so that an agent holding one does not invent a home for it:

- **A separate technical-debt file** - debt is a `debt` tag in the plan.
- **An issue tracker**, until the backlog outgrows a file - roughly 20-30 open items. The backlog is
  deliberately kept as one file above that threshold; the single ranked list is the point, and
  moving it to a tracker is separate work. See
  `docs/decisions/0038-how-the-documentation-is-organised.md`.
- **Community health files** - `CONTRIBUTING.md`, `CODE_OF_CONDUCT.md`, `SECURITY.md` - until people
  other than the owner contribute regularly.
- **`RELEASING.md`** and a **runbook file** - the release procedure is in
  `docs/decisions/0028-publish-effigies-runnable-jar.md` and `.github/workflows/release.yml`, and a
  second guide would restate it; this is not a deployed service, so there is no runbook.
- **Tutorials and an FAQ** - both go stale fast. Write a how-to instead, and file each answer where
  the table above says.
- **Per-subproject `DOC-MAP.md`, `docs/spec/README.md`, `docs/plan/README.md`, `docs/decisions/` or
  `CHANGELOG.md`.** See `docs/decisions/0032-consolidate-documentation-at-repository-root.md`.
- **A separate `DOC-MAP.md`/`docs/plan/README.md`/`docs/decisions/` instance inside
  `identigon.github.io`.** See
  `docs/decisions/0033-extend-documentation-coverage-to-identigon-github-io.md`.
- **`docs/quirks.md`, `docs/glossary.md`.** Not adopted; each specification member states known
  limitations and non-goals inline. Revisit if that stops being enough.
- **`docs/howto/`, `docs/sources/`.** No recurring operational procedures or externally pinned
  specifications yet; the quickstart README covers the one walkthrough.
- **`docs/archive/`.** Nothing has yet had its currency called into question strongly enough to
  archive rather than fix or delete.

## Adding a new kind of document

Write a fact down only if it will be read more than once and cannot be found by looking at the code,
configuration or layout. A new document needs a **distinct content, mutability and audience** from
everything in the artefacts table; sharing all three makes it a section or tag in the other. The
checker warns about a shared triple. Two files holding different facts of one kind, such as two
directories' `README.md` files, leave the warning.

Two exceptions, each marked in its purpose cell. An `**Alias**` only points at another artefact,
exists because a tool or reader looks for that path, and takes that artefact's properties. A file a
tool loads into every session, such as `AGENTS.md`, is `**Loaded every session**`. If it passes, add
it to the layout, artefacts and lifecycle tables in the same commit. A map that omits an artefact is
worse than no map, because it is believed.
