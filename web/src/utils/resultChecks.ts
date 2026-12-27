// What the two places that answer results to check by their rows share: the list across the catalog and the card of a column.

import type { LineageCheck } from "../api/lineageChecks";
import type { RowFailure } from "../hooks/useDecisionFailure";
import type { Decided } from "./decisionRefusal";

/** A row is a pair of columns and a classification, and is called by the three. */
const pairId = (check: LineageCheck) => `${check.from.id}:${check.to.id}`;
export const rowKey = (pair: string, classificationId: number) => `${pair}:${classificationId}`;
export const keyOf = (check: LineageCheck) => rowKey(pairId(check), check.classification.id);
export const failureKey = (failure: RowFailure) => rowKey(failure.pairId, failure.classificationId);

/** What is kept of a decision about [check] that did not go through. */
export const failureOfRow = (check: LineageCheck, decision: Decided, message: string): Omit<RowFailure, "attempt"> => ({
  pairId: pairId(check),
  classificationId: check.classification.id,
  decision,
  from: check.from.path,
  to: check.to.path,
  name: check.classification.name,
  message,
});

/** Of [failures], those no open dialog says already: the one that is open, about [asking], says the failure of its own decision. */
export const unsaidFailures = (failures: ReadonlyArray<RowFailure>, asking: LineageCheck | null, itsOwn: Decided) =>
  failures.filter((f) => !(asking && failureKey(f) === keyOf(asking) && f.decision === itsOwn));
