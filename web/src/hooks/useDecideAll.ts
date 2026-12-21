import { useEffect, useRef, useState } from "react";
import {
  DECISION_LIMIT,
  loadFoundSuggestions,
  type FoundSuggestions,
  type Suggestion,
  type SuggestionFilters,
} from "../api/suggestions";
import { isReady } from "../utils/suggestionRules";
import { useBeforeUnloadGuard } from "./useBeforeUnloadGuard";
import type { Pin } from "./useSuggestionFilters";
import type { DecisionKind, RunControl, RunProgress, RunResult } from "./useSuggestionDecisions";

/** The filter set a run is about, as it was on screen when the person pressed the button, with the names of the pins. */
export type RunScope = {
  filters: SuggestionFilters;
  table: Pin | null;
  asset: Pin | null;
  client: Pin | null;
  /** The two ends of the line of the graph's suggested links the list was opened from. */
  linkFrom: Pin | null;
  linkTo: Pin | null;
};

export type DecideAllPhase =
  /** Reading the rows the filters find, page by page. Nothing is decided. */
  | { name: "loading"; loaded: number; total: number }
  | { name: "failed"; error: unknown }
  /** What was found, for the person to look at before anything is decided. `refused`: the server refused the last reason. */
  | { name: "review"; scope: RunScope; found: FoundSuggestions; refused: unknown }
  | { name: "running"; kind: DecisionKind; scope: RunScope; found: FoundSuggestions; progress: RunProgress; stopping: boolean };

/**
 * "Decide all that were found": the rows of the filter set on screen are loaded first (`loadFoundSuggestions`), a dialog shows what
 * a decision would do with exactly those rows, and then `decisions.decideRun` sends them in batches, only ever the ids that were
 * loaded and counted. Pressing Stop ends the run before the next batch; so does leaving the page (a run that is not watched is not
 * continued), and a reload or closed tab is asked about by the browser. Nothing here is a filter sent to the server.
 */
export function useDecideAll(decisions: {
  busy: boolean;
  decideRun: (kind: DecisionKind, rows: ReadonlyArray<Suggestion>, reason: string | null, control: RunControl) => Promise<RunResult>;
}) {
  const [phase, setPhase] = useState<DecideAllPhase | null>(null);
  // Set at once, where a state would wait for the next render: a double click must not start two loads.
  const open = useRef(false);
  const stopRequested = useRef(false);
  /** Every load and run has a number; one that is not the current is cancelled and says nothing (so does one of a page that is gone). */
  const turn = useRef(0);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);
  useBeforeUnloadGuard(phase?.name === "running");

  async function start(scope: RunScope): Promise<void> {
    if (open.current || decisions.busy) return;
    open.current = true;
    stopRequested.current = false;
    const mine = ++turn.current;
    const current = () => mine === turn.current && mounted.current;
    setPhase({ name: "loading", loaded: 0, total: 0 });
    try {
      const found = await loadFoundSuggestions(scope.filters, {
        isCancelled: () => !current(),
        onProgress: (loaded, total) => current() && setPhase({ name: "loading", loaded, total }),
      });
      if (found && current()) setPhase({ name: "review", scope, found, refused: null });
    } catch (error) {
      if (current()) setPhase({ name: "failed", error });
    }
  }

  /** Closes the dialog while it only looks (loading, failed, review); a run is ended with `stop`. */
  function close() {
    if (phase?.name === "running") return;
    turn.current++;
    open.current = false;
    setPhase(null);
  }

  /** Decides what was found. Resolves with how the run ended, or null when there was nothing to run. */
  async function run(kind: DecisionKind, reason: string | null): Promise<RunResult | null> {
    if (phase?.name !== "review") return null;
    const { scope, found } = phase;
    const mine = ++turn.current;
    stopRequested.current = false;
    const of = kind === "approve" ? found.rows.filter(isReady).length : found.rows.length;
    setPhase({
      name: "running",
      kind,
      scope,
      found,
      progress: { sent: 0, of, batch: 1, batches: Math.ceil(of / DECISION_LIMIT), done: false },
      stopping: false,
    });
    const result = await decisions.decideRun(kind, found.rows, reason, {
      // Not a stop of its own, but the same: a person who left the page is not watching, so no further batch is started.
      shouldStop: () => stopRequested.current || !mounted.current,
      onProgress: (progress) => {
        if (mine === turn.current) setPhase((now) => (now?.name === "running" ? { ...now, progress } : now));
      },
    });
    if (result.outcome === "refused") {
      if (mine === turn.current) setPhase({ name: "review", scope, found, refused: result.error });
      return result;
    }
    if (mine === turn.current) {
      open.current = false;
      setPhase(null);
    }
    return result;
  }

  /** Ends a run before its next batch: what was sent is done. */
  function stop() {
    stopRequested.current = true;
    setPhase((now) => (now?.name === "running" ? { ...now, stopping: true } : now));
  }

  return {
    phase,
    /** A load, the dialog or a run is going on: nothing else may be decided meanwhile. */
    active: phase !== null,
    start,
    close,
    run,
    stop,
    /** The reason was edited: the server's refusal of the last one no longer applies. */
    clearRefusal: () => setPhase((now) => (now?.name === "review" ? { ...now, refused: null } : now)),
  };
}
