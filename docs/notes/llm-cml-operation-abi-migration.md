# Llm CML operation and ABI migration

The 0.2.4 patch is scoped to preserving the CML and packaged ABI of the 0.2.3 release. The Llm operation declarations and the transition to generated ABI belong to a separate migration.

In [ai.cml](../../src/main/cozy/ai.cml), `generate` and `chat` use the same heading level as `Llm`. Cozy 0.3.5 and 0.3.10 model metadata both interpret these headings as three services with zero operations. The intended signatures are `Llm.generate(GenerateRequest): GenerateResponse` and `Llm.chat(ChatRequest): ChatResponse`. The 0.2.3 CAR's authored ABI exports the component identity and no operations or entities. The newer generator derives services, types, and `LlmSession` from the CML model metadata and includes them in the packaged ABI.

For the migration, nest both operation declarations beneath the Llm operation section and verify that generated model metadata and the packaged ABI carry the intended input and output types. Compare the packaged ABI with the last public release, checking the component identity and version in the v2 ABI manifest (`abi-manifest.json`). Confirm the operation discovery and request contracts in a consumer running an official CNCF release. Select the release version from the verified ABI comparison.
