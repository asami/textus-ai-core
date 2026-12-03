# Provider route log

Textus AI records generic provider-route decisions in a separate JSON Lines
file at `~/.textus/logs/provider-routing.jsonl`. The JVM system property
`textus.ai.providerRouteLogDirectory` may select an absolute directory instead;
the filename stays `provider-routing.jsonl`. This log
is owned by Textus AI; it does not write the workflow or dispatch-skill logs.

Each line has schema `textus-ai.provider-route-event.v1`, a UTC timestamp,
`request_id`, `work_identity`, `attempt_id`, `route`, `event`, and `reason`.
The attempt identity is the existing route-attempt identity. Event values are
`candidate`, `preflight`, `dispatch`, `launch`, `return`, and `skip`. Reasons
are bounded categories rather than provider messages. A `launch` is recorded
only when a provider-attributed response receipt is observed; an admitted
dispatch alone does not establish a provider start. A response is positive
evidence of a start, but may be observed only on return. A transport timeout
without a response remains uncertain and does not imply a confirmed start.
A later provider response can add a launch observation after an uncertain
return without changing that return or its timeout receipt.
A return may be `completed`,
`declined`, `failed`, or `uncertain`. Routes remaining after a terminal
decision are recorded as skipped. The log excludes prompts, response bodies,
credentials, provider messages, model names and receipt traces.
`request_id` and `work_identity` are caller-supplied correlation identifiers
and are persisted verbatim for joins. Callers must not place prompts, secrets,
credentials, or sensitive paths in either identifier. The runtime cannot
distinguish such content from an opaque identifier. New log files use owner-only
permissions on POSIX filesystems; operators control existing files and the
permissions of any overridden directory. The current file writer requires POSIX
file permissions; unsupported filesystems leave logging unavailable.

Writing is best effort and asynchronous: a process exit, queue saturation, or
I/O failure may leave missing records. Logging failure does not change route
eligibility, allowance accounting, fallback or the result returned to callers.
The log is diagnostic evidence, not a complete accounting ledger.

Executable evidence: `ProviderRouteLogSpec` uses fake bindings and does not
contact a provider.
