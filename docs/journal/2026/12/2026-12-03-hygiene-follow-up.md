# Configuration Record integration: inherited maintenance

These records are non-normative follow-up work. They do not waive defects in
the structured configuration or daily allowance changes.

## HYG-TAI-RECORD-001 — Existing provider and build conventions

- Status: OPEN
- Discovered: 2026-12-03, focused configuration integration review.
- Repository: textus-ai-core.
- Locations: existing declarations in
  `src/main/scala/org/simplemodeling/textus/ai/provider/openai/OpenAiHostEvidenceVerifier.scala`,
  `OpenAiLedgerBackedAllowance.scala`, and `OpenAiTaskAllowanceLedger.scala`;
  existing ambient API sites in other provider/runtime sources;
  `src/main/car/abi-manifest.json` and `project/plugins.sbt`.
- Evidence: the focused review distinguishes inherited private naming and
  executor usage from the new effective-day and datastore decisions. CAR lint
  also reports no prior ABI baseline and the intentional development SNAPSHOT
  plugin selection.
- Category and priority: source/build maintenance, P2 before release readiness.
- Risk: conventions remain inconsistent; ABI compatibility with a previously
  released CAR is not established by the current manifest alone.
- Boundary: do not expand configuration integration into a provider concurrency
  redesign, blanket naming cleanup, plugin version change, or release workflow.
- Proposed task: inventory the inherited source conventions and qualify the
  release-specific ABI/plugin inputs in a separate bounded maintenance task.
- Related records: retain HYG-P9-004 for deprecated named arguments and
  HYG-P9-005 for the existing E25 fixture location; do not duplicate those items.

## HYG-TAI-RECORD-002 — Inherited compiler warnings

- Status: OPEN
- Discovered: 2026-12-03, focused configuration integration validation.
- Repository: textus-ai-core.
- Locations: termination matches in `AntigravityRuntimeProvider.scala`,
  `ClaudeCodeRuntimeProvider.scala`, and `CodexRuntimeProvider.scala`; usage
  matches in `runtime/TextusAiRunner.scala`; existing non-local returns in the
  OpenAI allowance sources and `TextusAiRunner.scala`.
- Evidence: compilation reports missing `NotStarted` and
  `TerminationUnconfirmed` cases, missing `AiTaskUsage.DailyReservation` cases,
  and Scala 3 warnings for non-local returns. These sites predate the current
  configuration repair. The separate six deprecated argument labels are already
  tracked by HYG-P9-004.
- Category and priority: compatibility and compiler maintenance, P2.
- Risk: newly encountered enum values can fail at runtime; non-local returns
  retain deprecated control flow.
- Boundary: these paths and control-flow contracts are outside the selected
  configuration, machine-share, clock and managed datastore repairs.
- Proposed task: cover the missing terminal/usage states with behavioral tests,
  then replace deprecated control flow without changing allowance semantics.
