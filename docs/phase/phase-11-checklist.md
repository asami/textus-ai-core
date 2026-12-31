# Phase 11 Acceptance Checklist

status=planned
phase=[Phase 11](phase-11.md)

- [ ] P11-01: The owner accepts the specification, in agreement with the FactScene
  contract of `textus-fact-lens`.
- [ ] P11-02: A FactScene obtained through CNCF before the call is used, and the
  runner receives no CNCF tool request.
- [ ] P11-02: The FactScene version and the class of each Fact are kept through the
  call.
- [ ] P11-03: A conclusion that refers to a Fact that was not supplied is reported as
  invalid output.
- [ ] P11-03: Unknown items stay unknown in the input, and a refusal or a failure is
  distinct from a conclusion.
- [ ] P11-03: A FactScene over the input budget is refused explicitly.
- [ ] P11-03: Observations and logs contain no Fact content.
- [ ] P11-04: The decision on requests during a call is recorded with its reasons and
  conditions.
- [ ] P11-05: With two users of different permissions, each call sees only its own
  FactScene. The conclusion is returned as unconfirmed AI explicit knowledge.
- [ ] Independent review, relevant tests and CAR lint completed.
