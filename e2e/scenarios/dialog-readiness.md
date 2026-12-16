# Dialog entrance readiness

- **Spec**: [tests/dialog-readiness.spec.ts](../tests/dialog-readiness.spec.ts)
- **Actors**: the seed administrator opening an unsaved database form
- **Owns** (exclusive server-side state): nothing — read-only; the form is cancelled

## Scenario: dialog actions wait for the entrance transition to finish

1. The admin opens Databases and chooses **New database**.
   - The test temporarily holds the real modal's computed opacity at zero with a browser-only
     style; API responses and production animation settings are unchanged.
2. The test asks the shared `readyDialog` helper for the form while it is held entering.
   - *Expected*: Playwright considers the modal visible, but the readiness helper does NOT
     resolve; a browser round-trip confirms the helper still waits.
3. The entrance hold is removed in `finally`.
   - *Expected*: the helper resolves only once computed opacity reaches one.
4. The admin cancels the unsaved form.
   - *Expected*: the modal disappears and no database is created.

## Not covered here (and why)

- The whole database lifecycle is covered by `databases.spec.ts`; this regression isolates the
  difference between DOM visibility and readiness without relying on a random timing failure.
