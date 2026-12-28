# Provider route log

Textus AI writes generic provider-route decisions and Codex caller
observations to `<checkout>/target/provider-routing.jsonl`. A parent Phase and
a dependency Task running in its own worktree each have a log in their own
`target` directory. The workflow and dispatch skill own their respective logs.

In a shared runtime, the caller passes the absolute `<checkout>/target` for
the current work item as an in-process `AiRecordRequest.properties` entry named
`textus.ai.providerRouteLogDirectory` with a `java.nio.file.Path` value. The
caller obtains the checkout from its admitted Session workspace. The property
applies to both generic dispatch and the Codex caller-observation contract.
Raw JSON metadata does not select a filesystem path. The selected log stays
with the invocation, including any late provider observations.

Without a per-call property, a dedicated JVM can select an absolute checkout
`target` using the existing system property of the same name. Otherwise,
Textus AI locates the nearest Git checkout from the process working
directory. Both a `.git` directory and a linked worktree's `.git` file mark a
checkout. A shared JVM can only distinguish the actual worktree when the caller
passes its Session workspace for each call. An unresolved destination leaves
generic diagnostic logging unavailable. A Codex observation that cannot be
persisted returns a failure. Existing Home logs remain readable at their
original location.

For post-work diagnosis or comparison, retain only the relevant JSONL rows or
check results under the workstation's dated
`~/backup/work.d/YYYY/MM/DD/<project>/<target>/` directory. Use the work
identity and attempt IDs to select and join records. The provider writes live
records to the checkout only. Keep any paths required by an existing Session.

Each line has schema `textus-ai.provider-route-event.v1`, a UTC timestamp,
`request_id`, `work_identity`, `attempt_id`, `route`, `event`, and `reason`.
The attempt identity is the existing route-attempt identity. Event values are
`candidate`, `preflight`, `dispatch`, `launch`, `return`, `timeout`, and `skip`. Reasons
are bounded categories rather than provider messages. A `launch` is recorded
only when a provider-attributed response receipt is observed; an admitted
dispatch alone does not establish a provider start. A response is positive
evidence of a start, but may be observed only on return. A transport timeout
without a response remains uncertain and does not imply a confirmed start.
A later provider response can add a launch observation after an uncertain
return without changing that return or its timeout receipt.
A return may be `completed`,
`declined`, `failed`, or `uncertain`. Routes remaining after a terminal
decision are recorded as skipped. The `effective-route-timeout` preflight
includes `effective_timeout_millis` and `limiting_factors`. The latter lists
the tied minima among route, binding, caller total, configured routing total,
configured OpenAI transport and managed HTTP limits. Timeout events distinguish
provider HTTP timeouts, timeouts before or after possible dispatch, and
evaluation timeouts. The log excludes prompts, response bodies,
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
Timestamps use the host clock at observation time so records can be compared
across processes, including when a task uses a controlled execution clock.

`ProviderRouteLogSpec` uses fake bindings to verify parent and dependency log
isolation, selection of retained rows, and correlation without provider calls.
