# Textus AI Development Strategy

status=draft
scope=internal development strategy
updated_at=2026-12-25

## Purpose

This strategy defines the development direction for Textus AI as the
provider-neutral AI execution runtime in the Textus technical system. It
sequences work without redefining CNCF ownership, CAR Review policy, or
provider-specific product behavior.

Textus AI is responsible for selecting and executing AI providers through the
CNCF `AiRunner` SPI. Applications own their domain policy, admitted evidence,
prompt contracts, and the decision to accept or reject an AI result.

## Development Principles

- Keep the component operation surface provider-neutral.
- Select provider, mode, model, limits, and tools through Textus AI-owned
  runtime profiles and application-purpose resolution.
- Keep review policy and provider fallback outside the runtime unless they are
  explicitly configured by the owning application.
- Prefer structured generation for domain integration and fail explicitly when
  output cannot satisfy the requested schema.
- Treat provider execution facts as attributable but never fabricate unknown
  provenance, usage, quota, or cost values.
- Make confidentiality the default: credentials and raw sensitive prompts or
  responses must not appear in public metadata or ordinary CallTree records.
- Promote settled behavior from notes to design and specification before
  declaring a phase complete.

## Existing Baseline

`textus-ai-runtime 0.2.0` provides the baseline on which the first formal
phase builds:

- component operations for `generate`, `chat`, and `generateRecord`;
- purpose-profile and request-level provider/model selection;
- Gemma/Ollama, OpenAI, and Google Gemini adapters;
- provider-neutral logical tools, including `url_context` and `web_search`;
- structured-record normalization and bounded retry; and
- response metadata and CallTree instrumentation.

This baseline predates the phase ledger. Its release history is evidence of
available behavior, not retroactive Phase completion evidence.

## Phase Overview

### Phase 1: CAR Review AI Execution Foundation

Goal: make Textus AI a safe and attributable execution dependency for bounded
CAR Review without absorbing Review policy into the runtime.

Scope:

- align the development dependency coordinates with the active Cozy generator
  contract;
- define normalized execution provenance, usage, limitation, and
  confidentiality vocabulary;
- add deterministic AI-provider fixtures for executable CAR Review scenarios;
- establish restrictive CallTree and metadata publication behavior;
- verify local and commercial structured execution failure semantics; and
- establish the CNCF lifecycle boundary for timeout, retry, cancellation, and
  concurrency.

Non-goals:

- no CAR Review rules, canonical Review Reports, or release-gate policy;
- no implicit local-to-commercial provider fallback;
- no automatic web retrieval for CAR Review purposes;
- no arbitrary process execution outside CNCF's managed-process capability; and
- no fabricated provider billing or unsupported cross-provider token equality.

Artifact: [Phase 1 dashboard](../phase/phase-1.md).

### Phase 2: Purpose Policy Runtime

Goal: make `AiRunnerRequirement.purpose` a strict, provider-neutral policy
boundary for application AI workflows.

Scope:

- require and validate purpose-profile resolution when a caller marks purpose
  as mandatory;
- resolve explicit provider, model, logical tools, and bounded execution policy
  from the selected purpose profile;
- reject absent profiles and unsupported provider/tool combinations rather than
  applying an implicit fallback; and
- propagate effective policy through runtime observability and enforce supported
  maximum-output, timeout, retry, and concurrency limits.

Non-goals:

- ArtScene caller integration, fetch-method fallback, prompts, and result
  schemas; and
- managed research orchestration, input-token budgeting, and cost
  admission/accounting.

Artifacts:

- [Phase 2 Dashboard](../phase/phase-2.md)
- [Phase 2 Checklist](../phase/phase-2-checklist.md)
- [ArtScene AI Fetch Purpose Contract Handoff](../journal/2026/07/2026-07-18-artscene-ai-fetch-purpose-contract-handoff.md)

### Phase 3: Execution Class and Accounting

Goal: introduce caller-selected execution classes alongside purposes and make
input-token and cost decisions attributable without inventing unavailable
provider facts.

Scope:

- define CNCF `executionClass` selection and purpose-plus-class resolution
  without exposing concrete provider/model selection;
- define stable provider-neutral execution facts for usage, estimation,
  accounting identity, and limitations;
- enforce execution-class policy input-token budgets before execution;
- support operator-owned rate schedules, explicit cost admission, and measured
  accounting where provider usage permits it; and
- record the decision boundary for any future runtime workflow without
  implementing application orchestration in this phase.

Non-goals:

- arbitrary agent process, network, write, credential, or provider-command
  access;
- fabricated usage, price, quota, or monetary-cost values;
- implicit provider/model/tool or application fetch-method fallback; and
- application evidence policy, source authority, or final domain-result
  acceptance; and
- managed-research or other multi-step runtime workflow implementation.

Artifacts:

- [Phase 3 Dashboard](../phase/phase-3.md)
- [Phase 3 Checklist](../phase/phase-3-checklist.md)

### Phase 4: Runtime Profiles and Application Purposes

Goal: replace configuration-defined model profiles and generic-purpose
inheritance with Textus AI-owned runtime profiles, standard purposes, and
strict bootstrap-registered application purposes.

Scope:

- supply `codex-cli` and `gemini` runtime profile defaults for all standard
  execution classes;
- supply the standard-purpose catalog and resolve bootstrap application-purpose
  registrations through it;
- apply merged CNCF runtime/execution-class overrides without allowing
  application callers to select concrete AI settings;
- reject the replaced model-profile, generic-purpose, base-purpose, and level
  configuration families structurally; and
- publish safe runtime-profile and effective execution-class facts.

Non-goals:

- no new CNCF `AiRunner` operation or CML operation;
- no application-owned provider/model/tool selector;
- no runtime workflow, scheduler, state store, or application fallback; and
- no implicit compatibility path for the replaced configuration families.

Artifacts:

- [Phase 4 Dashboard](../phase/phase-4.md)
- [Phase 4 Checklist](../phase/phase-4-checklist.md)
- [Runtime Profile and Application Purpose Specification](../journal/2026/07/2026-07-18-runtime-profile-and-application-purpose-specification.md)

### Phase 5: Local Gemma/Ollama Runtime Activation

Goal: expose the existing Gemma/Ollama adapter as a first-class, profile-owned
local runtime for application-purpose execution.

Scope:

- add the built-in `gemma` runtime profile with explicit defaults for every
  standard execution class;
- bind the selected profile to the existing CNCF HTTP adapter without exposing
  provider or model selection to application callers;
- use native Ollama as the default profile-owned runtime and resolve a CNCF
  managed service-container only when the operator explicitly selects
  `managed-docker`;
- document external endpoint precedence, managed-service configuration, and
  execution-class model tuning; and
- add deterministic profile, process-binding, and provider evidence, with an
  optional local Docker smoke verification.

Non-goals:

- no local-to-commercial provider fallback; and
- no CML operation or CNCF `AiRunner` contract change.

Artifacts:

- [Phase 5 Dashboard](../phase/phase-5.md)
- [Phase 5 Checklist](../phase/phase-5-checklist.md)

### Phase 6: Gemma-First Strategy and Provider-Neutral MCP Tool Orchestration

Goal: execute explicit bounded Gemma-first profiles and allow those profiles to
admit a named, operator-owned MCP tool set through the existing `generate` and
`chat` operations.

Scope:

- preserve application-purpose-only requests while a selected profile owns
  Gemma-first structured, tool-grounded, decomposed, validator-repair, and
  candidate-ranking execution;
- permit a second commercial provider only in an explicit Gemma-first profile
  and only for classified availability, timeout, malformed output, domain,
  evidence, or ambiguity outcomes;
- call an operator-configured application acceptance Operation between bounded
  attempts without moving domain rules into Textus AI;
- consume the CNCF MCP client Port and its admitted named server sets;
- keep MCP server selection, endpoint policy, credentials, tool allowlists,
  and transport settings under operator/runtime ownership;
- resolve MCP tool availability only from the selected runtime profile and
  execution class;
- run bounded provider function-call continuations for Gemma/Ollama, Anthropic
  Messages, OpenAI, and Google Gemini while preserving each provider's built-in
  web tools;
- keep Codex CLI, Antigravity CLI, and Claude Code CLI as profile-fixed managed-process providers
  outside the runtime-owned function loop; and
- publish redacted tool execution facts, limits, and structured failures to
  response metadata and CallTree records.

Non-goals:

- no new CML operation, and no direct application-caller MCP endpoint,
  server, header, or tool selection;
- no implicit fallback in conventional profiles and no fallback for policy,
  authorization, capability, credential, input, admission, or resource-limit
  failures;
- no provider-native remote-MCP pass-through in the initial slice;
- no stdio, SSE, arbitrary subprocess, arbitrary HTTP, or arbitrary
  filesystem MCP transport; and
- no assumption that every Gemma/Ollama model supports tool calling.

Artifacts:

- [Phase 6 Dashboard](../phase/phase-6.md)
- [Phase 6 Checklist](../phase/phase-6-checklist.md)

### Phase 7: Cost-Aware AI Operations Evidence Framework

Goal: use Sanpomap as the development driver to build a reusable framework that
resolves detailed AI purposes and collects capability, acceptance, usage,
latency, and cost evidence from selected practical operations. Start from
specification-based choices and improve them as operational evidence
accumulates.

Scope:

- select representative Sanpomap location-investigation, requirement, and
  Scenario-generation flows as executable development drivers;
- decompose each flow so deterministic code owns YAML/DSL structure,
  coordinates, validation, and final assembly while AI calls produce only
  bounded semantic content;
- use local Gemma for suitable `simple-work` and `standard-work` tasks, including
  extraction, classification, candidate organization, and bounded drafting;
- use a managed CLI or remote API route only for an explicitly registered
  application purpose that requires Web-grounded research, structured output,
  provider tools, or stronger thinking;
- treat provider-standard tools as AI route capabilities and cost-bearing
  execution facts used by logic selection;
- apply CNCF Operations and MCP tools in CNCF-owned execution and pass admitted
  evidence to AI, rather than presenting those capabilities as provider tools;
- increase the resolution of the existing Textus AI purpose catalog so each
  Sanpomap AI step resolves a reusable provider-neutral purpose before runtime
  binding;
- observe the selected route during ordinary operation without automatically
  duplicating a paid request across providers;
- consume immutable comparison cases from `textus-corpus` and record route
  arms, runs, and observations through `textus-experiment`, using their
  assembled CNCF component SPI surfaces rather than implementation imports;
- allow execution-plan arms to distinguish provider route and workflow shape,
  including one-shot prompts, staged prompts, and local-first compositions;
- record provider calls, local/commercial allocation, reported usage,
  elapsed time, capability facts, failure class, and accepted-result rate;
- derive API cost from a versioned operator rate schedule and observed usage,
  without inventing a per-call monetary cost for subscription-backed CLI
  execution;
- use explicit call and cost budgets for occasional comparison replay; and
- promote the initial plausible allocation into tunable runtime profiles,
  application-purpose defaults, prompt contracts, and Sanpomap executable
  specifications.

Boundaries:

- Sanpomap owns task decomposition, source authority, domain validation,
  Scenario/Requirement DSL compilation, and final acceptance.
- Textus AI owns application-purpose resolution, provider execution,
  provider-standard tool handling, and safe execution facts; it does not
  acquire a hidden Sanpomap or CNCF Operation/MCP workflow.
- The preceding boundary is a Phase 7 target. Current Phase 6
  `tool-grounded` and `prompt-grounded` strategies still orchestrate CNCF tools
  inside Textus AI. SP-00 establishes the CNCF-composed path for new Phase 7
  application flows before detailed-purpose routing depends on it; the legacy
  strategies remain bounded compatibility behavior until separately decided.
- Provider use is selected by registered application purpose and execution
  class, not by caller-supplied provider, model, CLI option, or endpoint.
- A detailed purpose owns a reusable usage profile describing behavior,
  grounding, output, prompt shape, and provider-standard tool requirements. It
  is selected by a registered application purpose and remains distinct from a
  provider/model runtime profile.
- Runtime profiles may bind a detailed purpose explicitly before using its
  execution-class default. This is operator-owned deterministic selection, not
  caller choice or runtime failure fallback.
- A hybrid run is an explicit application composition of admitted AI calls. It
  is not an implicit provider fallback after an arbitrary failure.
- Generated YAML is not accepted as an AI-authored artifact when deterministic
  serialization can produce it from validated semantic records.
- Live CLI and Gemma evidence is opt-in heavy validation. Deterministic fixtures
  remain the closure authority for failure and boundary behavior.
- Exhaustive cross-provider measurement is deferred. Phase 7 closes on the
  evidence framework and one useful operating composition, not on statistical
  proof of a globally optimal provider allocation.

Artifacts:

- [Phase 7 Dashboard](../phase/phase-7.md)
- [Phase 7 Checklist](../phase/phase-7-checklist.md)

## Phase Ordering

Phase 1 was reopened on 2026-07-16 after the user clarified that Codex CLI is
a primary purpose of the runtime extension. The initial closure checkpoint
remains valid for the completed Gemma/OpenAI/Gemini contract work, but does not
claim Codex CLI support. The controlled Codex CLI provider, its CNCF
managed-process capability, and the sibling-CAR caller-scope integration were
completed on 2026-07-18.

## Process Status

- Phase 2: complete on 2026-07-18.
- Phase 3: complete on 2026-07-18.
- Phase 4: reopened and reclosed on 2026-07-18 for the application-purpose
  registration correction.
- Phase 4 release follow-up: on 2026-07-19, executable evidence confirmed
  late application Port binding after runtime scope creation retains the
  registered concurrency policy; the phase remains closed.
- Phase 4 runtime compatibility follow-up: on 2026-07-20, Codex profiles for
  the GPT-5.6 model family gained a managed CLI version gate. The phase remains
  closed because this hardens the existing runtime binding without changing the
  runtime-profile, standard-purpose, or application-purpose contracts.
- Phase 4 configuration-boundary follow-up: on 2026-07-20, Gemma, OpenAI, and
  Google provider assembly became dependent only on merged CNCF configuration.
  The phase remains closed because this removes an ambient bootstrap fallback
  without changing its public contracts.
- Phase 5: complete on 2026-07-21. The opt-in `GemmaOllamaLiveSpec` verified
  the managed Docker service, retained model volume, `gemma:2b` generation,
  and stop-on-shutdown cleanup through the component-facing runner path.
- Phase 6: reclosed on 2026-07-22 after PC-01 completed the five-class
  runtime-profile matrix, direct `gemma-work-*` `gemma3:12b` evidence, and the
  Gemma-first thinking policy. Sanpomap deliberately uses one-shot generation
  and deterministic validation; live repair is not a production or closure
  requirement.
- Phase 6 managed-CLI follow-up: on 2026-07-22, the `antigravity-cli` profile added
  an explicitly enabled CNCF managed-process binding for local Antigravity CLI.
  Deterministic specifications cover fixed sandboxed plan-mode headless
  execution, one CNCF-bounded text prompt argument, Web capability admission,
  and safe JSON metadata. Authenticated live evidence confirms the actual `agy`
  JSON response contract while authentication remains operator-owned.
- Phase 6 provider-neutral orchestration follow-up: on 2026-07-22,
  `prompt-grounded` execution added a bounded question/evidence loop for plain
  generation providers. Textus AI resolves and invokes only CNCF-admitted
  Operation/MCP tools, strips provider-native tool selection, and publishes
  counts and digests without prompt, argument, evidence, or provider payloads.
- Phase 7: complete on 2026-07-23. It establishes the cost-aware operational
  evidence framework, detailed-purpose runtime bindings, safe observation
  recording, and one assembled Sanpomap/CNCF/Corpus/Experiment reference flow.
  The framework records evidence without assuming that any provider allocation
  is optimal or requiring exhaustive replay.
- Phase 7 separates provider-standard tools from CNCF-owned Operation/MCP
  evidence application. `researchScenarioDsl` composes admitted CNCF evidence
  outside Textus AI, passes it as bounded ordinary input, and rejects a
  runner-owned CNCF tool loop.
- The CNCF child-context SPI supports assembled Corpus and Experiment calls;
  commit `5ce3128e` records that framework boundary.
- Closure artifacts: [Phase 7 dashboard](../phase/phase-7.md),
  [Phase 7 closure](../phase/phase-7-closure.md),
  [AI Operations Evidence Framework](../design/ai-operations-evidence-framework.md),
  and [Phase 7 AI Operations Evidence Specification](../spec/phase-7-ai-operations-evidence.md).
- Phase 8 now defines persisted replay reservation and a completed-run
  accumulated-evidence policy. Broad provider/cost measurement and optimization
  remain later work before extending the public operation surface.

### Phase 8: Persisted Comparison Replay Scheduling

Goal: replace the Phase 7 stateless comparison-admission gate with durable,
operator-bounded replay reservations owned by Textus Experiment and consumed by
applications through assembled CNCF SPI calls.

Scope:

- retain a reservation lifecycle for reserve, consume, cancel, expiry, and
  audit;
- enforce per-run replay-count and budget envelopes without provider selection;
- retain only safe scheduling facts and opaque evidence references; and
- establish deterministic Sanpomap assembled-SPI evidence; and
- define completed-run accumulated-evidence comparison without provider ranking
  or cost inference.

Non-goals:

- provider execution, provider/model/tool selection, automatic fan-out,
  broad provider measurement, and cost optimization.

Closure artifacts: [Phase 8 dashboard](../phase/phase-8.md),
[Phase 8 closure](../phase/phase-8-closure.md),
[scheduler specification](../spec/phase-8-comparison-replay-scheduler.md), and
[accumulated-evidence policy](../spec/phase-8-accumulated-evidence-comparison.md).

### Phase 9: Codex JSONL Response and Execution Observations

Goal: complete the existing Codex JSONL adapter draft as a standalone Textus AI
feature, independently of sm-workflow integration.

Scope:

- consume completed agent messages from the managed Codex JSONL response;
- distinguish useful completion from tool output and failed or unfinished turns;
- preserve generate, generateRecord, chat and the existing unprofiled plain-output route;
- publish optional runtime-owned execution observations without inventing absent facts; and
- verify the adapter through deterministic and controlled managed-process executable specifications.

Non-goals:

- sm-workflow execution, skill integration, or an sm-workflow completion prerequisite;
- parent conversation/context transfer, attached-context execution, or semantic source-action dispatch;
- real-time streaming delivery, broader process permissions, or mandatory paid AI validation.

Status: closed 2026-10-11, effective in the verified final local phase-release
commit bound by `textus-ai-phase9-closure-20261011@1`. Step P9-JL / Slice
P9-JL-01 is accepted in `42c14dc`. Focused acceptance passed 42 tests, the
accumulator 100, and the identity repair 3; the final full suite passed 195
tests in 25 suites with five opt-in live tests canceled. Independent Step,
the one comprehensive Phase, and focused repair reviews returned PASS. CAR
lint has no FAIL, with two disclosed warnings. Six nonblocking Hygiene records
are persisted with no unpersisted findings or Development Candidate records.

Development inputs remain `0.2.3-SNAPSHOT` with CNCF `0.5.3-SNAPSHOT`.
Earlier R8 verification retains its historical scope; Phases 1-8 are not
reopened. Controlled fixtures establish managed process/response behavior,
not actual model computation, parent-context transfer or sm-workflow acceptance.
Runtime help execution remains unverified. No successor starts; publication,
product deployment and push are excluded.

Artifacts:

- [Phase 9 Dashboard](../phase/phase-9.md)
- [Phase 9 Checklist](../phase/phase-9-checklist.md)
- [Phase 9 Completion Journal](../journal/2026/10/2026-10-11-phase-9-completion.md)

## Document Roles

- `docs/strategy/` defines direction and phase ordering.
- `docs/phase/` is the current engineering ledger and source of phase status.
- `docs/notes/` holds exploratory and replaceable analysis.
- `docs/design/` records stable boundaries and decisions.
- `docs/spec/` records implementation-facing, testable behavior.
- `docs/journal/` records chronological history.

## Planned structured Domain Rule evaluation (2026-11-26)

Schedule within sm-workflow Phase 25.5, after CNCF Phase 114 typed evaluation SPI is available and before sm-workflow integration. Track delivery in [Phase 10](../phase/phase-10.md) and its [checklist](../phase/phase-10-checklist.md). Implement the CNCF SPI via Textus AI provider-neutral structured output contracts for Predicate, Selection and typed Value; map to OpenAI Structured Outputs and capability-aware alternatives. Validate schema and domain constraints; preserve decline/refusal, failure and invalid output separately from valid false. Reuse registered purpose and operator-owned deterministic routing, verified free allowance, explicit paid authorization, safe accounting and CNCF capability boundaries. Avoid recursive routing and provider leakage into CNCF. Qualify deterministic fixtures, opt-in live OpenAI integration, and Corpus/Experiment accuracy and economics across prompt complexity and model routes. Initial sm-workflow consumer uses Predicate and Selection. CNCF Phase 114.1 is not a prerequisite.

## Planned OpenAI allowance refresh and daily/monthly routing (2026-11-28)

`textus-ai-core` provides reusable daily allowance refresh and daily/monthly
credit selection through its normal execution/admission interface. sm-workflow
Phase 25.4 P254-07 calls this feature as a consumer. The implementation belongs
to Textus AI and extends its existing allowance ledger and OpenAI routing; it
is not a Workflow-specific scheduler or a second consumer-owned quota ledger.

Refresh verified allowance evidence on the first eligible request after a UTC
day change and on evidence expiry, sharing it by organization/model group/day
across processes under the same operating-system user. Textus AI owns one
shared allowance store in that user's home, resolved through the Textus AI
home configuration. All Textus AI consumers under that user share the store
across runtimes, components and working directories. Each consumer keeps its
own workflow data. Preserve existing reservations and reconciliation history.

Account by OpenAI organization, model group and UTC day within the user's
store. Apply any configured user cap alongside the organization allowance in
the same reservation operation. Reconcile use from other homes or tools against
the provider's shared organization allowance. Require a verified bound for
concurrent or delayed external usage before admitting requests from a home
whose store covers only part of the organization traffic.

Prefer eligible daily groups and consider explicitly authorized monthly credit
only after all applicable daily routes are confirmed exhausted. Resume daily
priority when verified capacity returns. Unknown/stale/incomplete allowance or
failed reservation is not exhaustion and cannot trigger monthly fallback.
User-cap refusal carries its own typed outcome and leaves the monthly route
unavailable on that basis.
Verify external traffic through the existing usage/reconciliation authority;
reserve bounded credit before dispatch, settle actual usage and retain uncertain
reservations. No paid overage or automatic top-up is authorized by this route.

Textus AI owns home connection/policy configuration, verification,
refresh, route selection, reservation, settlement and typed admission/refusal.
Qualify these at the producer with offline fixtures for rollover/expiry,
concurrency across consumers sharing a home, independent homes sharing an
organization, usage delay, exhausted/unknown allowance and credit limits.
sm-workflow owns its bounded request and consumes the provided result and
attribution, retaining normal Workflow/result Admission. Phase 25.4 reuses
covering producer results and verifies the actual selected artifact and consumer
connection. This is planned producer delivery, not an implementation, publication
or live-account verification claim; it does not reopen completed Textus AI Phases
or change the separate Phase 10 structured-evaluation scope.

## Planned FactScene input (2026-12-25)

[Phase 11](../phase/phase-11.md) ([checklist](../phase/phase-11-checklist.md)) lets
generative AI reason on a FactScene, the Facts that `textus-fact-lens` selects for a
user context. The conclusion is returned as unconfirmed AI explicit knowledge, with
references to the Facts used, and is never a Fact. The first route obtains the
FactScene through CNCF before the call and follows the Phase 7 policy unchanged.
Whether a model may request Facts during a call is a separate decision within the
Phase. It depends on `textus-fact-lens` Phase 1 and does not change the scope or
schedule of Phase 10 or the allowance work above. See the
[note](../notes/fact-scene-input.md).
