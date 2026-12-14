# Codex model-family resolution

The typed Scala interface `AiModelFamilyProfile` has capability identity
`textus-ai.codex-model-family-resolution.v1`. A new selection records its
family, source, packaged profile revision, concrete model, effort and supplied
Codex availability. Effort belongs to the assignment, independently of family.
The packaged revision `textus-ai.model-families.v1` supplies Sol
`gpt-6.2-sol`, Astra `gpt-6.3-astra`, Terra `gpt-6.1-terra` and Luna
`gpt-6-luna`.

For each family, `textus.ai.model-families.<family>` in
`~/.textus/config.conf` takes precedence over the same key in
`~/.textus/config.json`, followed by the packaged value. The resolver reads
but does not modify these files. A malformed winning value is a configuration
failure, not a request for a lower-priority default. A malformed configuration
file is also a failure. The source identifies the layer; the selection retains
the chosen model even if an operator later changes the file.

`CallerRole.resolveC` resolves new caller-role selections and `_execute_c`
uses it for an explicit role. The deprecated `CallerRole.selection` resolves
the same operator Home with unknown availability and raises a configuration
failure because its legacy return type cannot carry a `Consequence`. New callers
should use `resolveC`. Existing recorded selections must be read as
recorded; `reselectC` explicitly creates a new selection for pending work.
Availability is supplied independently by a caller that has evidence. An
unavailable model stays selected and is marked unavailable, without substitution;
unknown means that no availability evidence was supplied. Availability does
not establish provider eligibility or allowance. Callers must not launch an
unavailable model. Ordinary dispatch currently supplies unknown because it has
no Codex availability authority.

For an explicit caller role selected by the generic record adapter, response
metadata includes `ai.task.caller_model`, `ai.task.caller_effort`,
`ai.task.caller_family_capability`, `ai.task.caller_family`,
`ai.task.caller_family_source`, `ai.task.caller_family_revision`, and
`ai.task.caller_model_availability`. Source is `home-conf`, `home-json`, or
`packaged`; availability is `available`, `unavailable`, or `unknown`.
Persist these values with the assignment and read them back without resolving
again. This contract does not change the separate provider-routing policy.

## Fresh assignment resolution, version 2

Resolve the `AiRunner` SPI contract `textus-ai.codex-assignment-resolution.v2`
and call `generateRecord` with an empty prompt and no properties. Set
`ai.task.contract` to that capability and `ai.task.assignment` to a JSON
object containing exactly either `family`, `effort`, and `availability`, or
`role`, `effort`, and `availability`. Families are `sol`, `astra`, `terra`,
and `luna`; effort is `minimal`, `low`, `medium`, `high`, or `xhigh`.
Availability is `available`, `unavailable`, or `unknown` and is a caller
observation about Codex, not an API eligibility determination. Invalid names
and malformed requests fail. An unavailable selection is returned as such;
it must not be launched, and no substitute is selected.

The response is an empty record with metadata `ai.task.contract`,
`ai.task.selection_kind` (`explicit` or `role`), `ai.task.caller_family`,
`ai.task.caller_family_source`, `ai.task.caller_family_revision`,
`ai.task.caller_model`, `ai.task.caller_effort`, and
`ai.task.caller_model_availability`. Persist these exact values for an
assignment; reading a retained decision does not resolve it again. The typed
Scala equivalent is `AiModelFamilyProfile.resolveAssignmentC` with an
`AssignmentRequest`. Both routes use the same read-only Home precedence and
packaged profile described above.

For a new v2 role-derived choice, `hardest` selects Sol, `mechanical` selects
Luna, and `small`, `ordinary`, `sol-medium`, and `difficult` select Terra.
The supplied effort remains independent. The v1 role-only operation and its
historical difficult and sol-medium selections retain their original meaning;
the v2 mapping does not reinterpret saved values.
