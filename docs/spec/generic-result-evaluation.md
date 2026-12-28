# Generic result evaluation

Textus AI Core owns route selection for `textus-ai.generic-dispatch.v1`.
Use the ordinary runner capability probe for
`AiResultEvaluator.capability` (`textus-ai.generic-result-evaluation.v1`).
On a supporting runner, add `AiResultEvaluator.property(evaluator)` to
`AiRecordRequest.properties`. The property name is
`textus-ai.generic-dispatch.result-evaluator`. The helper carries the typed
callback over the component boundary using a Java `Function[Record, Json]`
and shared CNCF data types. The evaluator runs in-process. It must be
thread-safe and should return promptly. The existing encoder and wire request
fields keep their meanings.

The evaluator receives a structured `Record` after schema validation.
`Accepted` returns `api-completed`. `NeedsAdditionalContext` returns
`needs-additional-context` with the answer in `AiRecordResponse.record`.
`Rejected(reasonId)` fails the attempt and continues with the next eligible
route. Use a stable identifier of 1–128 ASCII letters, digits, dots, colons,
underscores or hyphens, beginning with a letter or digit. Exceptions, invalid
evaluator results and evaluation deadline expiration stop dispatch with
`evaluation-failed`. A provider result whose outcome is unconfirmed stops
with `api-uncertain`. When a rejection has occurred and eligible routes are
exhausted, the result is `no-usable-answer`. A subsequent daily route
configuration error retains the earlier evidence and returns
`route-preparation-failed`.

When an evaluator is supplied, a configured daily route must return verified
pre-dispatch exhaustion before credit is eligible. `verified-free-v1`
excludes credit for evaluated requests. Existing requests without an evaluator
keep their routing and response semantics.

Read the ordered attempts from response metadata `ai.task.route_attempts`.
For evaluated attempts the existing envelope adds an `evaluation` object with
`disposition`, `elapsed_millis`, and applicable `reason_id`, `cause` and
`answer` fields. The `answer` is the validated Record represented as a JSON
object for a rejection or evaluation failure. The attempt keeps its route,
attempt ID, provider elapsed time and receipt. A completed or additional-context
answer identifies its attempt with `active_attempt_id`. Provider receipts and
settlement reflect actual usage even when the evaluator rejects the answer.
The provider route JSONL stores bounded events only.

## Bounded route timeouts

Set any of the following keys in each Mini or Air host's
`~/.textus/config.conf`. The example contains the shipped defaults in seconds.

```hocon
textus.ai.routing.timeout {
  local-seconds = 90
  daily-seconds = 60
  credit-seconds = 60
  total-seconds = 240
}
```

The ordinary launcher loads this file alongside Home JSON and other runtime
configuration. The resolved values override the corresponding timeout in
the selected route profile. Omit a key to use its profile value and omit
`total-seconds` to use 240 seconds. Existing custom profiles supply fallback
route maxima in milliseconds. Values must be positive whole seconds, with a
maximum of 3,600 for local and 86,400 for daily, credit and total. Invalid
values fail component initialization with the offending key.

The earlier of the request's `ai.task.generic.maxLatencyMillis` and the
configured total bounds the whole call. Each route uses the minimum of
the remaining total, its route limit, the binding limit and the known
transport limits. The routed Ollama binding uses the route limit by default.
Explicit legacy `textus.ai.gemma.timeout-seconds` and
`textus.ai.openai.timeout-seconds` settings remain upper bounds. When present,
the CNCF-managed `textus.subsystem.http-execution.plan` connect/read maxima
also cap the request. The CNCF host owns that grant. Ensure its maxima cover
the desired route times. OpenAI may shorten an individual send further when
its verified reservation expires sooner. The profile settings leave the
standalone provider ping probe's request deadline intact.

Encoding and evaluation consume the overall budget. Keep the consumer's
`maxLatencyMillis` above 150,000 for full local and daily attempts, or above
210,000 when the policy can advance through all three. A 240,000 ms caller
limit matches the default host total and allows 30 seconds for overhead
across all three full attempts. Apply the same or a longer deadline to any
outer invocation that must wait for those attempts.

The provider-route log records the effective timeout and limiting factors
at preflight and the observed timeout reason when a route times out.
