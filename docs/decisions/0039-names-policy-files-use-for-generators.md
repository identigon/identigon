---
status: "accepted"
date: 2026-12-25
decision-makers: David Conneely
---

# 39. Which names do policy files use for the generators?

## Context and Problem Statement

`directIdStrategy` in a policy file took the constant names of the Java enum `DirectIdStrategy`,
such as `ALTEREGO_EMAIL`. Users report that the vocabulary is hard to learn, and named this prefix.
It names an internal library, which someone writing a policy has no other reason to know about, and
no other setting's values carry one.

`ALTEREGO_GENERIC` has a second problem. It keeps the shape of the original value and carries no
guarantee that the result is fictional (ADR-0021), and ADR-0029 and ADR-0031 require an author to
choose it deliberately. The name does not tell the author what they are choosing.

Policies already in use contain the current names, and `DirectIdStrategy` is public API for library
callers.

## Considered Options

- Keep the names, and rely on the scaffolded draft to explain them.
- Rename the policy-file values only, and keep accepting the old ones.
- Rename the policy-file values only, and reject the old ones from the next major version.
- Rename the Java constants as well.
- Replace the role-specific strategy settings with one `strategy` setting.

## Decision Outcome

Chosen option: "Rename the policy-file values only, and keep accepting the old ones", because the
file is where users meet the names, and neither existing policies nor library callers need to
change.

- A policy file uses the constant's name without `ALTEREGO_`: `EMAIL`, `NAME`, `NINO`.
- `ALTEREGO_GENERIC` becomes `SHAPE_PRESERVING`, which states what the generator does.
- The old names are deprecated. They give the same result, and `validate` and `run` print a warning
  that names the replacement.
- The draft policy, error messages and the DPIA report use the new names.
- The Java constants do not change. `DirectIdStrategy.policyName()` gives a constant's name in a
  policy file.

Renaming the Java constants was rejected because it breaks callers without helping anyone who writes
a policy file. One `strategy` setting was rejected because separate settings show which values each
role accepts.

This record does not settle when the old names stop working, the names of the roles, or whether the
generator for a `QUASI_ID` column needs a setting of its own instead of sharing `directIdStrategy`.

### Consequences

- Good, because an author can read a policy without knowing the name of an internal library.
- Good, because `SHAPE_PRESERVING` no longer hides what the author is choosing.
- Bad, because a value has one name in Java and another in a policy file, so documentation for
  library callers has to give both.
- Bad, because the `transformation` text in the DPIA report changes, which affects anything that
  matches on the old names.
- Neutral: the generated data does not change, because no strategy name is an input to it.

## Confirmation

`YamlConfigTest` checks that every generator is accepted under both names, and that only the old
name gives a warning. `ScaffoldCommandTest` checks that the draft lists every new name and no old
one.
