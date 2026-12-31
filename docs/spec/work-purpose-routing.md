# Purpose-aware AI routing

`textus-ai.work-routing.v1` extends generic dispatch and the structured
Claude endpoint with a typed work classification. Use `workKind`,
`workPurpose`, `executionClass` and `independenceRequired` together.
`reasoning` remains accepted on generic dispatch and must agree if supplied
with `executionClass`. Independent review requires explicit independence.
The caller supplies the independence facts used in its own authorization.
For example, merge these fields into the existing `ai.task.generic` JSON
for an integration review:

```json
{
  "workKind": "independent-review",
  "workPurpose": "integration",
  "executionClass": "advanced-thinking",
  "independenceRequired": true,
  "claudeAllowed": true
}
```

The result carries `ai.task.work_kind`, `ai.task.work_purpose`,
`ai.task.execution_class` and `ai.task.independence_required`. Existing
`ai.task.route_attempts` correlate route, receipt and evaluation. A
`dispatch_selection` reports the model and effort submitted and the
actual reserved daily token count when observed. A receipt reports the actual
provider and model independently of that selection.

The local qualified model retains first priority. The daily stage selects
only eligible cells and attempts the verified 1M pool before the verified
10M pool. Difficult reviews exclude the 10M pool and all Terra models.
A classified or unclassified review preserves that exclusion on credit and
in the recommendation returned to an authorized caller. Credit eligibility,
verified daily exhaustion, and accounting still come from existing provider
admission. An unconfirmed cloud or CLI send stops purpose-aware dispatch.
Ollama keeps the existing fallback on a known local timeout.
For explicitly classified work, verified exhaustion of the machine's
effective daily share also permits consideration of the next eligible pool.
It does not authorize credit. Credit on a daily-plus-credit host still
requires verified provider allowance exhaustion for the eligible daily path.
Disabling a work table's daily cells does not make the host prepaid-only.

A host may override one destination cell using
`textus.ai.work-routing.<workKind>.<workPurpose>.<executionClass>.<destination>`.
An omitted cell uses the built-in choice. Destinations are `openai-daily-1m`,
`openai-daily-10m`, `openai-prepaid`, and `claude-cli`. A fixed cell is
`{"enabled":true,"model":"sonnet","effort":"provider-default"}` and a
disabled cell is `{"enabled":false}`. A prepaid cell may use
`{"enabled":true,"executionClass":"advanced-thinking"}` to resolve the
existing prepaid class model and effort. Daily cells use qualified models
of the intended pool. Unsupported choices and prohibited combinations
fail before any provider invocation.

Automatic Claude selection uses the effective execution class after the
purpose minimum is applied. The same selection drives bounded dispatch and
file WorkOrders for eligible reviews, strategy and repairs.

| Class | Claude model | `--effort` |
| --- | --- | --- |
| `simple-work` | Sonnet | `low` |
| `simple-thinking` | Sonnet | `medium` |
| `standard-work` | Sonnet | `medium` |
| `advanced-thinking` | Sonnet | `high` |
| `deep-thinking` | Opus | `medium` |

The selected Claude effort is the submitted argument. The provider receipt
reports the observed model separately and does not claim that Claude echoed an
effort value. `provider-default` in an existing cell inherits the work-table
effort for that model. In particular an override to Opus inherits `medium`.
Opus `high` and `max` need an explicit model and effort from the same trusted
Home file for the applicable cell. Project or launcher overrides cannot
enable these levels.

Deep-thinking OpenAI uses Astra at `medium`, including eligible daily 1M and
prepaid. Daily Astra counts the exact Responses input before reservation and
only adds generation controls to it. Prepaid Astra uses Responses and retains
prepaid spending and deferral checks. The current complimentary monthly
allocation parser does not qualify Astra, so deep-thinking skips that route.
Other classes retain the existing monthly eligibility and sizing rules.

For example, to request Opus `high` explicitly for a deep integration review,
use this Home JSON cell:

```json
{
  "textus.ai.work-routing.independent-review.integration.deep-thinking.claude-cli": {
    "enabled": true,
    "model": "opus",
    "effort": "high"
  }
}
```

With `claudeAllowed: true`, generic dispatch can use the admitted Claude
no-tools program after the eligible API routes. The default is false.
`verified-free-v1` restricts classified requests to free provider routes.
For standalone structured Claude execution, send the classification JSON
in `ai.task.work-routing`. The resolved Claude model and effort are passed
explicitly as `--model` and `--effort`. A statically admitted no-tools program
must pin both selections. The managed process limit still caps the route.

## Candidate-bound independent review

`textus-ai.independent-review.v1` is the bounded review contract. Send an
`AiRecordRequest` with `ai.task.contract` set to that capability,
`ai.task.generic` in the existing generic-dispatch shape, and `ai.task.review`
containing `candidateIdentity` and `candidateRevision`. The generic fields
must select supplied content, `independent-review`, an explicit purpose and
execution class, `independenceRequired: true`, and `verified-free-v1`.
Supply the existing encoder and result-evaluator properties. Do not supply
`claudeAllowed`, a requested model, tools, a caller fallback, or a thinking
model. AI Core selects the eligible external route after the local result is
unusable. The evaluator's `needs-additional-context` means an evidence request.

The encoder returns a compact or otherwise valid JSON string with exactly
`requestId`, `workIdentity`, `candidateIdentity`, `candidateRevision`, `work`,
`acceptance`, `evidence`, and `outputShape`. The first four must match the
request metadata, the three content fields must be non-null, and `outputShape`
must equal the request schema as JSON. Count the UTF-8 bytes of this exact
string, including whitespace and escapes: the bound is 524,288 bytes and may
be lowered by `maxInputBytes` and the selected provider's own limits.

Provide `textus-ai.independent-review.state-owner` as a
`java.util.function.Function[String,String]`. Each call receives JSON with
`contract: "textus-ai.review-state-owner.v1"`, `operation` (`admit` or
`observe`), `request_id`, `work_identity`, `candidate_identity`,
`candidate_revision`, `route`, `model`, `attempt_id`, and
`evidence_continuation` (a string or null). An `observe` call also carries
`disposition` and `receipt` (an object or null). Dispositions are
`not-started`, `completed`, `failed`, `uncertain`, and `needs-evidence`.
The receipt carries observed provider/model, usage kind and values, and any
available reservation, group and provider identifiers. Return exactly
`{"admitted":true}` or `{"admitted":false}` to admission, and exactly
`{"recorded":true}` to a successful observation. Invalid replies, callback
exceptions, or recording failures stop dispatch.

For a bounded WorkOrder, the state owner runs on the thread that issued the
synchronous dispatch. The provider worker prepares and preflights the exact
candidate, waits for that thread to admit it, and can begin execution only
within the original route deadline. The same dispatch thread records outcome
and confirmed non-dispatch, including before considering another candidate.
An expiry before execution does not start the provider. An expiry after the
worker may have started execution retains an uncertain outcome and prevents
another send.

The caller must atomically enforce candidate freshness and durable admission,
record observations, and prevent duplicate or late adoption across calls and
restarts. A confirmed `not-started` may permit another eligible candidate;
an external result, failure, or uncertain outcome cannot authorize another
route. To answer `needs-evidence`, add both `evidenceContinuation` and
`continuationRoute` to `ai.task.review`. The route must be the already bound
`local-ollama`, `openai-daily`, `openai-complimentary-monthly`, or `claude-cli`;
the owner must authorize the continuation for the original request, work,
candidate, route, and model. Retain the original request and work identities.
The opaque `evidenceContinuation` identifies the prior `needs-evidence`
binding, including its attempt and model; the owner rejects a crossed or stale
binding. The new attempt has a distinct identity even when the request identity
is unchanged. Local execution also passes through owner `admit` and `observe`.
A recorded local rejection or confirmed not-started result permits selection of
an external route; a local evidence request stops and stays on local for the
authorized continuation. No other route is tried during a continuation.

For bounded review, candidate attempt IDs are deterministic for the request,
work, candidate revision, route, model and continuation reference. Ordered
`ai.task.route_attempts` entries retain each selected daily candidate's ID,
model, pre-send decline and receipt before the eventual attempt. The owner
receives the same candidate ID in its admission and observation callbacks. Results retain the generic `ai.task.route_attempts` envelope and its
receipt and evaluation evidence.

For review execution, `provider_attempt_id` in the provider-routing JSONL
details is the prepared `AiTaskRequest.id`; it differs between an initial
request and an evidence continuation. Candidate selection, preflight, dispatch,
response, return and late-output events carry `review_attempt_id`, matching
the owner callback and the ordered route-attempt `attempt_id`. Daily candidates
can share the prepared provider request while retaining distinct review IDs;
join on both fields with `request_id` and `work_identity`. A candidate refused
in preflight is attributed before owner admission and has no provider send.
The legacy top-level JSONL `attempt_id` remains the route-level identifier.

`textus-ai.claude-large-review.v1` is the separate Claude-only entry. Supply the
same WorkOrder string as the request prompt, the same output schema and
evaluator and state-owner properties, `ai.task.work-routing` with the explicit
independent review classification, and `ai.task.review` containing
`requestId`, `workIdentity`, `candidateIdentity`, `candidateRevision`, and
`attemptId`, plus optional `evidenceContinuation`. The process input is the
compact JSON serialization of `{"prompt": <WorkOrder string>, "schema":
<schema object>}`. Its UTF-8 length, including JSON escaping, must be at most
2,097,152 bytes; `ai.task.encoded_bytes` reports this length. This entry needs
the separately managed `textus-ai-claude-large-review-v1` program and grant,
with a sufficient stdin limit and the selected model pinned. An absent grant
returns `not-started`; it does not widen the existing program or host policy.
The caller retains the same durable candidate and adoption obligations. The
entry reports completed, needs-additional-context, no-usable-answer,
evaluation-failed, api-failed, api-uncertain, or not-started, with request,
work, candidate, attempt and observed receipt metadata.

## Candidate-bound review and repair WorkOrders

Select `textus-ai.work-order-routing.v1` for `review`,
`independent-review`, `program-repair`, or `compiler-repair`. Use the
candidate-bound review packet and state owner described above. Classify the
actual work with its purpose, execution class and independence requirement.
Supply the encoder property as `java.util.function.Supplier[Consequence[String]]`
and the evaluator as `textus-ai.generic-dispatch.result-evaluator`. In
`ai.task.generic`, explicitly set `routingPolicy` to `default-v1` when the
request may use configured prepaid credit, or `verified-free-v1` to exclude
prepaid. The prepaid binding still requires a zero microunit budget and
enforces its organization, execution-class and account limits.

Up to 100,000 UTF-8 bytes of the exact encoded packet, Core considers local
Ollama first. Up to 524,288 bytes, Core then considers verified daily,
verified complimentary monthly, prepaid and bounded Claude CLI in order.
The caller's `maxInputBytes` can lower the bounded limit. A confirmed
pre-dispatch refusal permits the next eligible candidate. Daily exhaustion
evidence is not a prerequisite for eligible prepaid on this capability.
A provider result, failure or uncertain send terminates external selection.
A caller can use Codex if Core returns no usable result. Evidence requests
may continue on the admitted route and model, including
`openai-prepaid-credit` when the policy authorizes it. Each attempt retains
the same receipt and correlation fields as bounded independent review.
A bounded successful result has disposition `api-completed`.

Use `textus-ai.claude-large-work-order.v1` above 524,288 bytes with the
same metadata, state owner, evaluator, and managed program as the large review
entry. This capability accepts the same four work kinds as the bounded
WorkOrder entry. It reports the exact WorkOrder UTF-8 size as
`ai.task.encoded_bytes` and the compact Claude process envelope size as
`ai.task.process_input_bytes`, which must fit within 2,097,152 bytes. Its only
provider route is the admitted large Claude program.

The existing generic and review-only capability names retain their previous
selection rules. Both WorkOrder entries use the existing model and effort table
and operator overrides. Difficult reviews continue to exclude Terra.

When verified daily routing requires an OpenAI token count, that sizing
request does not consume the generation attempt. A successful count followed
by a confirmed pre-generation refusal such as insufficient daily allowance
permits the next eligible route. An unconfirmed count stops external
selection. The daily attempt records `input_count` separately from the
generation receipt.
If the managed generation transport confirms non-dispatch after a daily
reservation, the same live request can try the next daily group. The
original reservation stays in allowance accounting and the durable request
claim remains in force.

## Large file-reference WorkOrders

Select `textus-ai.claude-file-work-order.v2` when the original WorkOrder is
larger than 524,288 UTF-8 bytes. Keep the original byte count even when the
manifest is smaller. Use a concise instruction and acceptance summary as
`AiRecordRequest.prompt`, the normal output schema as `schema`, and the
existing large-entry candidate identity and classification documents in
`ai.task.review` and `ai.task.work-routing`. The inline v1 capabilities remain
available for existing callers.

Set `ai.task.work-order-files` to a JSON object with `workspaceId`,
`originalWorkBytes`, and `files`. The workspace ID is the caller's admitted
CNCF candidate workspace alias. Each of the at most 256 entries contains a
literal workspace-relative `path`, `kind` (`source`, `diff` or `evidence`)
and `editable`. Only a repair may mark an issued source as editable. The
caller selects materials cleared for disclosure. The runtime rejects
absolute, escaping and credential/control paths. The compact instructions,
schema and file list must fit within 128 KiB. A referenced file contributes
no bytes to this admission limit.

Pass the existing state-owner and evaluator properties as JDK functions.
Both `admit` and `observe` state-owner messages carry `workspace_id`,
`original_work_bytes`, `file_scope` and the JSON boolean `admitted_text: true`
on this capability. The flag signals that the request supplied the mandatory
admitted-text verifier. The actual read or edit is checked separately, and the
`observe` disposition records the outcome. Admit only the current issued
candidate, exact file scope, and authorized continuation. The runtime uses
CNCF workspace file operations within that caller scope. The tools provide
ranged UTF-8 text reads and a conditional replacement of one unique span in
an existing editable file. Reads are limited to 16 MiB per file and 16,000
Unicode code points per tool result. The underlying CNCF workspace write limits
and managed process deadline and dialogue budgets still apply when tools run.
No aggregate referenced-data size is checked at routing admission.

Results use the established large-entry dispositions. `ai.task.encoded_bytes`
reports the original byte count; `ai.task.process_input_bytes` reports the
compact envelope. `ai.task.workspace_id` and `ai.task.changed_paths` (JSON
array) identify the workspace and observed successful direct edits. The
caller observes the actual Git delta and owns independent validation and
adoption. A failed or uncertain response can include retained partial edits.
It cannot authorize a different provider or an automatic retry.

The canonical `org.simplemodeling.textus.AiRuntime` component descriptor
exports the `claude-work-order` process program group. Its Sonnet and Opus
definitions and the dedicated `textus-ai-claude-work-order` bridge are in
`META-INF/textus-ai-runtime/` in the CAR's main JAR. On a CNCF runtime that
supports packaged program imports, the calling component imports
`textus-ai-claude-file-work-order-sonnet-v2` and
`textus-ai-claude-file-work-order-opus-v2`. CNCF admits the import using the
Home setting `textus.subsystem.process-execution.packaged-programs` for this
provider and group. Home supplies the absolute Claude CLI path and the
selected environment entries. CNCF uses a dialogue-capable driver to run the
bridge, which requires Python 3.8 or newer at `/usr/bin/python3`.

Legacy host registrations use the same program identities and these fixed
arguments:

```text
--claude /absolute/path/to/claude --model sonnet
```

Pin `opus` in the Opus program. The packaged definitions add a literal
`["--effort", "<level>"]` template for the supported levels. The complete
vector allows six arguments and up to 8,192 UTF-8 bytes. Existing manual
registrations require the new executable and templates. The program uses the
managed WorkArea with no caller input files or artifacts.
Supply scoped File ReadOnly
or Manage permission on the issued workspace and the host-approved CLI auth
environment. The bridge keeps its own cwd separate from the candidate and
uses an explicit MCP configuration for the two file tools. Claude's built-in
tools and project/user setting discovery are disabled in this invocation.
A host applying centrally managed Claude Code settings must admit this program
only when those settings preserve the supplied tool and hook restrictions.

On the file-reference v2 entry, the caller also supplies property
`textus-ai.claude-file-work-order.admitted-text` as a JDK
`BiPredicate[String, String]`. Bind this function to the issued candidate's
retained text. It receives the exact workspace-relative path and the full
UTF-8 text AI Core obtained for the current operation. Compare that same
buffer against the issued text, including for diff and evidence entries.
A second read from live storage in the callback would not attest the buffer
about to be disclosed.

A file WorkOrder that fails provider preflight returns `not-started` with
`ai.task.preflight_stage` and a bounded `ai.task.reason`. This distinguishes
invalid output schema, file scope, classification or routing model, input
envelope, deadline, dialogue availability, process admission and program
binding. A malformed outer request remains a structured request failure.
Owner refusal uses `review-state-admission-refused`. An invalid or failing
owner acknowledgement uses `review-state-admission-error`. A blocked local
claim uses `review-state-claim-guard-refused`. If recording a possibly executed
attempt fails, the disposition remains uncertain. `ai.task.result_rejection_reason`
keeps the evaluator's rejection reason when recording also failed. The caller
can read the rejected Record and the observed process exit independently of
adoption. An owner returning only
`false` owns the finer stale, duplicate and persistence diagnostics.

A false result or callback exception terminates the dialogue before it can
return the differing data. The disposition is `api-uncertain` with reason
`file-content-outside-admission`. After a confirmed direct edit, the current
attempt uses the exact text it last wrote for subsequent reads and edits
of that file. The same check applies before each conditional edit. Previously
confirmed edits remain available for downstream inspection after a refusal.
