# Why Facts are prepared outside Textus AI

Date: 2026-12-25\
Status: design rationale, not a contract\
Related: [FactScene as input](../../../notes/fact-scene-input.md), [Phase 11](../../../phase/phase-11.md)

## Problem

Three kinds of inference are to work together: RDF knowledge, rules and generative
AI. The first two give nearly certain, explainable results. The third fills gaps
that no rule describes. The order, and the boundary between their results, had to
be settled.

## Selected order

Facts from data, RDF information and rules are prepared first and become the input
of generative AI. The owner described this as formal knowledge prepared by Textus,
with generative AI computing on its tacit knowledge.

## Alternatives

| Question | Alternative | Reason it was not selected |
| --- | --- | --- |
| Who prepares Facts | Textus AI gathers and derives them | It would mix provider execution with permissions, rules and domain meaning, which this component leaves to others |
| How AI results are classed | A third class of Fact | A rule could use an unconfirmed result as a premise, and one error would spread as derived Facts |
| What AI results are called | Opinion | The published definitions of AI tacit and explicit knowledge already have a place for a generated result. Before confirmation it is unconfirmed AI explicit knowledge |

## The policy question

Phase 7 decided that CNCF gathers evidence before an AI call and that the runner
does not select CNCF tools. The reasons were attribution, bounded cost and a clear
owner of admission. Requesting Facts during a call would relax this.

The first planning record treated the policy as an obstacle to the FactScene. It is
an obstacle only to requests made by the model. A FactScene obtained in advance
fits the policy as it is. Separating the two lets the useful part proceed without
deciding the harder one.

## Tradeoffs

- Facts prepared in advance can miss something the model turns out to need. The
  answer can then say what is unknown, and the application can ask again.
- Requiring references to supplied Facts limits free answers. In return, a person
  can check the grounds before confirming the conclusion.
