import { useState } from "react";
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
      setFailure((current) => {
        const another = decision && (current?.pairId !== decision.pairId || current.classificationId !== decision.classificationId);
        return another ? current : null;
      }),
    leave: (left, next) => {
      const pair = pairOf(left);
      if (pair !== null && inPanelOf(pair) && pairOf(next) !== pair) setFailure(null);
    },
  };
}
