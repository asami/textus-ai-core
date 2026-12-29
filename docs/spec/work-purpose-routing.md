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

For example, to pin Opus for a focused re-review at the standard execution
class, use this Home JSON cell:

```json
{
  "textus.ai.work-routing.independent-review.focused-rereview.standard-work.claude-cli": {
    "enabled": true,
    "model": "opus",
    "effort": "provider-default"
  }
}
```

With `claudeAllowed: true`, generic dispatch can use the admitted Claude
no-tools program after the eligible API routes. The default is false.
`verified-free-v1` restricts classified requests to free provider routes.
For standalone structured Claude execution, send the classification JSON
in `ai.task.work-routing`. The resolved Claude model is passed as a fixed
`--model` argument. A statically admitted program must already pin that
model. The managed process limit still caps the route.
