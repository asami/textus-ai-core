# Phase 11 - FactScene Input and Unconfirmed AI Explicit Knowledge

status=planned
planned_at=2026-12-25
strategy=[Textus AI Development Strategy](../strategy/textus-ai-development-strategy.md)
checklist=[Phase 11 Checklist](phase-11-checklist.md)
notes=[FactScene as Input to Generative AI](../notes/fact-scene-input.md)
depends_on=`textus-fact-lens` Phase 1

## Goal

Execute generative AI on a FactScene, and return a conclusion that names the Facts
it used and cannot be mistaken for a Fact.

## Work Items

| ID | Work item | Status |
| --- | --- | --- |
| P11-01 | Specification of FactScene input, references to Facts and the result type | planned |
| P11-02 | Execution with a FactScene obtained before the call, under the Phase 7 policy | planned |
| P11-03 | Validation of references, unknown items, input budget and safe observations | planned |
| P11-04 | Decision on requests for Facts during a call; no implementation without a separate approval | planned |
| P11-05 | Joined acceptance with `textus-fact-lens` and one application | planned |

P11-01 can start as design work with `textus-fact-lens` P1-A. P11-02 starts after
the owner accepts both specifications.

## Boundaries

- Textus AI makes no Facts, evaluates no rules, decides no permissions and
  registers no Candidates.
- Phase 7 stays closed and its policy stays in force. Phase 6 strategies are not
  extended for this Phase.
- [Phase 10](phase-10.md) keeps its scope and its schedule within sm-workflow Phase
  25.5. Phase 11 reuses its typed output if available and does not delay it.
- The planned allowance and routing work in the strategy has no Phase number and is
  not affected.

## Closure

All checklist items are verified, deterministic tests pass without live providers,
and an independent review is complete. Planning does not start execution.
