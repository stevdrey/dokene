# Operations summary contract fixtures — v1

Synthetic examples of `GET /api/operations/summary` ([ADR 0042](../../../../../../../docs/adr/0042-operational-read-model.md)), shared by the backend and the operations dashboard (issue [#464](https://github.com/stevdrey/dokene/issues/464)).

Two consumers read `summary.json`, and both fail on any incompatible change:

- backend: `OperationsContractFixturesTest` feeds each valid example through the real `OperationsSummaryController` and requires the written JSON to equal the example exactly, compares `enums` with the Java enums, and requires the examples to cover every last run state, provider state and availability, a capped count and an empty due age;
- frontend: `src/features/operations/__tests__/operationsApi.test.ts` narrows every example to the TypeScript contract in `src/features/operations/types`, and `OperationsDashboard.test.tsx` renders the dashboard from the same examples.

Rules:

- Data is synthetic only. The response carries no identifier, and no example may add one.
- Renaming, removing or retyping a member, or removing an enum value, is a breaking change: add a `v2` directory and amend ADR 0042; do not edit `v1` in place.
- A new enum value is added in the same PR that updates the Java enum, `enums`, at least one example and the TypeScript lists. Until a frontend knows a value, it shows that section as unavailable, never as a default.
