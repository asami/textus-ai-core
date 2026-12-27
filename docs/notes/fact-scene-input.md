# FactScene as Input to Generative AI

Status: working note, not a contract\
Date: 2026-12-25\
Plan: [Phase 11](../phase/phase-11.md)\
Rationale: [Why Facts are prepared outside Textus AI](../journal/2026/12/2026-12-25-fact-scene-input-direction.md)

Textus prepares explicit knowledge, and generative AI reasons on it with its AI
tacit knowledge. The prepared input is a FactScene: the Facts selected for a user
context, made by `textus-fact-lens`. Facts are the last of three stages: Information, Idea
and Fact. People confirm Information in `textus-knowledge-workbench`. This note covers what Textus AI does with it.
Statements marked *proposal* or *open* are not decided.

## Terms

| Term | Meaning |
| --- | --- |
| Information | Knowledge that a person has confirmed and registered through the Workbench |
| Idea | The abstraction over Information, BoK terms and Entities, from which Facts are made |
| Fact | An object, or a term/predicate/term triple. Its class is data or derived |
| FactScene | Facts for one user context and interest, with grounds and versions |
| Unconfirmed AI explicit knowledge | A conclusion produced by generative AI. It is not a Fact until a person confirms it and it is registered as Information |

## Responsibilities

| Component | Responsibility |
| --- | --- |
| `textus-fact-lens` | Makes the FactScene, decides what the user may read, and publishes it through MCP |
| CNCF | Obtains admitted evidence before an AI call, and provides the Rule Engine |
| Application | Selects the purpose, asks for the FactScene, validates the result, and decides whether to register it as a Candidate |
| `textus-knowledge-workbench` | Holds a registered conclusion as a Candidate, where a person confirms it as Information |
| Textus AI | Executes the call, keeps Facts and the conclusion apart, and returns the conclusion with its references |

Textus AI does not make Facts, evaluate rules, decide permissions or register
Candidates.

## Two ways to supply a FactScene

**Before the call.** The application obtains the FactScene through CNCF and passes
it as bounded input. The policy accepted in
[Phase 7](../spec/phase-7-phase-6-strategy-compatibility.md) already describes this
route: CNCF composes Operation and MCP evidence, and the runner receives no tool
request. It needs no change of policy.

**During the call.** The model asks for more Facts, or for an inference under a
condition, through MCP. The Phase 7 policy excludes this for new application
flows. The Phase 6 `tool-grounded` and `prompt-grounded` strategies can do it, but
are kept only for compatibility.

The owner wants Facts to be generated in advance, obtained through MCP, and also
extended by dynamic inference. Proposal: deliver the first way first, and decide
the second separately. Dynamic inference does not by itself require the second
way, because an application can request it before the call.

If the second way is adopted, at least these conditions have to hold: only the
read operations of `textus-fact-lens` are admitted, the user context comes from
the caller and not from the model, the number and size of requests are bounded,
and every FactScene used is recorded.

## Input and result

Proposals:

- The prompt uses the terms of the FactScene. It keeps data and derived Facts
  distinguishable and includes unknown items as unknown.
- The FactScene keeps its version through the call.
- The result refers to the Facts it used by identifier. A reference to a Fact that
  was not supplied is an invalid result.
- The result is typed and named as unconfirmed AI explicit knowledge. It never
  carries the class data or derived.
- A FactScene over the input budget is refused or narrowed by its owner. Textus AI
  does not drop Facts silently.
- Logs and observations keep versions, counts and references, not Fact content,
  under the present confidentiality principle.

## Relation to Phase 10

[Phase 10](../phase/phase-10.md) lets Textus AI evaluate a typed judgment for CNCF.
That result is an AI judgment and is already kept distinct from Facts. Phase 11
concerns the input and the naming of free or structured conclusions. The typed
output and validation of Phase 10 should be reused.

## Open questions

| Question | Settled by |
| --- | --- |
| Whether a model may request Facts during a call | The owner, Phase 11 |
| Whether a final decision may use an AI judgment as declared evidence | The owner, CNCF Phase 114.1 |
| Form of the FactScene | `textus-fact-lens` Phase 1 |
| How a conclusion refers to Facts when it becomes a Candidate | Textus Knowledge Workbench plan |
