import { useRef, useState } from "react";
import type { Decided } from "../utils/decisionRefusal";
import type { LineageSelection } from "../utils/lineageGraph";

/** What a decision about a result is about: the pair of columns, and the classification. */
type Decision = { pairId: string; classificationId: number };

/** A decision (a mark, "does not need it" or taking that back) that did not go through, and why. */
type DecisionFailure = Decision & { to: string; message: string };

export type DecisionFailures = {
  failure: DecisionFailure | null;
  /** What the panel of a pair says itself: not the failure of another classification than the one it warns of. */
  inPanelOf: (pairId: string) => DecisionFailure | null;
  report: (failure: DecisionFailure) => void;
  /** Forgets what failed, or only if it is of [decision]: what is said of another pair or classification stays. */
  clear: (decision?: Decision) => void;
  /** As the person goes from one choice to another: what was said about the pair they leave has been on screen. */
  leave: (left: LineageSelection | null, next: LineageSelection | null) => void;
};

const pairOf = (selection: LineageSelection | null) => (selection?.kind === "pair" ? selection.pair : null);
const sameDecision = (a: Decision, b: Decision) => a.pairId === b.pairId && a.classificationId === b.classificationId;

/**
 * Kept by the page and not by the button that was pressed: the person may have left the panel before the answer came, and reading
 * the answer again may have taken the button, or the whole panel, away. What is not shown in its panel is shown above the picture.
 * [drawn] is the classification the picture draws, if any.
 */
export function useDecisionFailure(drawn: number | null): DecisionFailures {
  const [failure, setFailure] = useState<DecisionFailure | null>(null);
  const inPanelOf = (pairId: string) =>
    failure?.pairId === pairId && (drawn === null || failure.classificationId === drawn) ? failure : null;
  return {
    failure,
    inPanelOf,
    report: setFailure,
    clear: (decision) =>
      setFailure((current) => (decision && (current === null || !sameDecision(current, decision)) ? current : null)),
    leave: (left, next) => {
      const pair = pairOf(left);
      if (pair !== null && inPanelOf(pair) && pairOf(next) !== pair) setFailure(null);
    },
  };
}

/** What a row of a list of results failed at. `attempt` tells one failure from the next, also of the same words. */
export type RowFailure = DecisionFailure & { decision: Decided; from: string; name: string; attempt: number };

/**
 * The same for a list, where several rows can be under way at once: one failure is kept for each pair, classification and
 * decision, so that a second never takes the place of another row's, nor of what another decision of the same row failed at.
 */
export function useRowFailures() {
  const [failures, setFailures] = useState<ReadonlyArray<RowFailure>>([]);
  const attempts = useRef(0);
  return {
    failures,
    report: (failure: Omit<RowFailure, "attempt">) => {
      attempts.current += 1;
      const attempt = attempts.current;
      const again = (other: RowFailure) => sameDecision(other, failure) && other.decision === failure.decision;
      setFailures((current) => [...current.filter((other) => !again(other)), { ...failure, attempt }]);
    },
    clear: (gone: (failure: RowFailure) => boolean) => setFailures((current) => current.filter((failure) => !gone(failure))),
  };
}
