import { useRef, useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { ApiError } from "../api/http";
import {
  approveSuggestions,
  rejectSuggestions,
  type Suggestion,
  type SuggestionDecision,
  type SuggestionSkipReason,
} from "../api/suggestions";
import { refreshAfterDecision } from "../utils/suggestionInvalidation";
import { isDatabaseBusy } from "../utils/saveError";
import { isReady } from "../utils/suggestionRules";
import { batchesOf } from "../utils/suggestionRun";

export type DecisionKind = "approve" | "reject";

/** Why a suggestion was left as it was: the server's reason, or that it was not sent because it needs a closer look. */
type SkipWhy = SuggestionSkipReason | "NEEDS_LOOK";

type Skipped = { row: Suggestion; why: SkipWhy };

/** What a decision did, for a person to read until they dismiss it. */
export type DecisionReport = {
  kind: DecisionKind;
  /** How many suggestions were decided. */
  decided: number;
  /** How many assets an approval gave a history line: summed over the batches, so with `batches` above 1 an upper bound (an asset in two batches is counted twice). */
  changed: number;
  /** How many requests the server answered for this report: 1 for a decision, more for a run. */
  batches: number;
  /** The first ones left as they were (at most `REPORT_ROWS_LIMIT`), with the row as it was when they were selected. */
  skipped: Skipped[];
  /** How many more were left as they were than `skipped` lists: hundreds of rows do not make a report nobody can read. */
  moreSkipped: number;
  /**
   * Set when a run of many batches did not get to its end. `left`: the rows that certainly still wait, those of the batches that were
   * never sent. `uncertain`: the rows of the request that failed, which the server may have decided before the answer was lost; none
   * where the server said it saved nothing (a busy database), and those are then counted in `left`.
   */
  run?: { outcome: "stopped" | "failed"; left: number; uncertain: number; error?: unknown };
};

/** How many skipped rows a report names; the rest are counted. */
const REPORT_ROWS_LIMIT = 50;

/**
 * Where a run is: `sent` of `of` rows are handled, and the next batch is `batch` of `batches`. `done`: no batch will be sent any
 * more (the last one was answered, or the run ended early) and only the refresh of the lists is left.
 */
export type RunProgress = { sent: number; of: number; batch: number; batches: number; done: boolean };

/** What a person and the page say to a run: whether to stop before the next batch, and where it is. */
export type RunControl = { shouldStop: () => boolean; onProgress: (progress: RunProgress) => void };

/**
 * How a run ended. `refused`: the server refused the reason of a rejection at the first batch, nothing was decided and there is
 * no report (the dialog shows it at its field). `nothing`: another decision is running, or there was nothing to send.
 */
export type RunResult = { outcome: "done" | "stopped" | "failed" | "refused" | "nothing"; error?: unknown };

/** How long a decision waits for the lists to be refreshed before it lets the person go on: the decision itself is made. */
const REFRESH_PATIENCE_MS = 8000;

/** The rows the server left, with the rows as they were when sent. */
function serverSkips(sent: ReadonlyArray<Suggestion>, decision: SuggestionDecision): Skipped[] {
  const byId = new Map(sent.map((row) => [row.id, row]));
  return decision.skipped.flatMap(({ id, why }) => {
    const row = byId.get(id);
    return row ? [{ row, why }] : [];
  });
}

function reportOf(
  kind: DecisionKind,
  totals: { decided: number; changed: number; batches: number },
  skipped: ReadonlyArray<Skipped>,
  run?: DecisionReport["run"],
): DecisionReport {
  return {
    kind,
    decided: totals.decided,
    changed: totals.changed,
    batches: totals.batches,
    skipped: skipped.slice(0, REPORT_ROWS_LIMIT),
    moreSkipped: Math.max(0, skipped.length - REPORT_ROWS_LIMIT),
    run,
  };
}

const needsLook = (rows: ReadonlyArray<Suggestion>): Skipped[] => rows.map((row) => ({ row, why: "NEEDS_LOOK" as const }));

/** The refresh after a decision, which neither fails nor hangs it: the answer is in, and the lists catch up on their own. */
async function refreshWithPatience(refresh: () => Promise<unknown>): Promise<void> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const patience = new Promise<void>((resolve) => {
    timer = setTimeout(resolve, REFRESH_PATIENCE_MS);
  });
  try {
    await Promise.race([refresh().then(() => undefined), patience]);
  } catch {
    // The lists refetch on their own; a failed refresh is not a failed decision.
  } finally {
    clearTimeout(timer);
  }
}

/**
 * Approving and rejecting the rows that are selected, one at a time: while one runs (the request and the refresh after it) another
 * does nothing. An approval sends only the rows that are ready, and names the others in the report as not sent. A request that fails
 * leaves everything as it was (the caller keeps the selection) and is kept in `error`; one that succeeds gives a `report`, refreshes
 * what a decision touches, and is handed to `onDecided` with the ids that were decided and the ones that were left.
 *
 * `decideRun` is the same for many rows: batches of at most `DECISION_LIMIT`, one after the other under the same guard (so no
 * second run and no decision of ticked rows meanwhile), the caches refreshed once at the end, one report for all of it.
 */
export function useSuggestionDecisions(onDecided: (decided: number[], left: number[]) => void) {
  const queryClient = useQueryClient();
  const [report, setReport] = useState<DecisionReport | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [refreshing, setRefreshing] = useState(false);
  const [runningBatches, setRunningBatches] = useState(false);
  const running = useRef(false);
  const mutation = useMutation({
    mutationFn: ({ kind, ids, reason }: { kind: DecisionKind; ids: number[]; reason: string | null }) =>
      kind === "approve" ? approveSuggestions(ids) : rejectSuggestions(ids, reason),
  });

  /** Resolves true when the server took the decision (whatever it skipped), false when nothing was sent or the request failed. */
  async function decide(kind: DecisionKind, rows: ReadonlyArray<Suggestion>, reason: string | null = null): Promise<boolean> {
    if (running.current) return false;
    const sent = kind === "approve" ? rows.filter(isReady) : rows;
    if (sent.length === 0) return false;
    const notSent = rows.filter((row) => !sent.includes(row));
    running.current = true;
    setError(null);
    try {
      const decision = await mutation.mutateAsync({ kind, ids: sent.map((row) => row.id), reason });
      setReport(
        reportOf(kind, { decided: decision.decided, changed: decision.changed, batches: 1 }, [...serverSkips(sent, decision), ...needsLook(notSent)]),
      );
      onDecided(
        sent.map((row) => row.id).filter((id) => !decision.skipped.some((skip) => skip.id === id)),
        [...decision.skipped.map((skip) => skip.id), ...notSent.map((row) => row.id)],
      );
      setRefreshing(true);
      await refreshWithPatience(() => refreshAfterDecision(queryClient));
      return true;
    } catch (failure) {
      setError(failure);
      return false;
    } finally {
      setRefreshing(false);
      running.current = false;
    }
  }

  /**
   * Decides all of these rows in batches, one request after the other. `control.shouldStop` is asked before every batch: what was
   * sent is done, the rest waits. A batch that fails ends the run: the rows of the batches never sent still wait (`left`), the rows
   * of the failed one are `uncertain` (the server may have committed and only the answer been lost; the refresh shows what is true),
   * but for a busy database, which decided none of them: they still wait too. Whatever happened, the caches are refreshed once at the
   * end and one report tells it all.
   */
  async function decideRun(
    kind: DecisionKind,
    rows: ReadonlyArray<Suggestion>,
    reason: string | null,
    control: RunControl,
  ): Promise<RunResult> {
    if (running.current) return { outcome: "nothing" };
    const sent = kind === "approve" ? rows.filter(isReady) : rows;
    if (sent.length === 0) return { outcome: "nothing" };
    const notSent = kind === "approve" ? rows.filter((row) => !isReady(row)) : [];
    running.current = true;
    setRunningBatches(true);
    setError(null);
    const groups = batchesOf(sent);
    const totals = { decided: 0, changed: 0, batches: 0 };
    const skipped: Skipped[] = [];
    const decidedIds: number[] = [];
    let handled = 0;
    let uncertain = 0;
    let outcome: "done" | "stopped" | "failed" = "done";
    let failure: unknown;
    try {
      for (const [index, group] of groups.entries()) {
        control.onProgress({ sent: handled, of: sent.length, batch: index + 1, batches: groups.length, done: false });
        if (control.shouldStop()) {
          outcome = "stopped";
          break;
        }
        let decision: SuggestionDecision;
        try {
          decision = await mutation.mutateAsync({ kind, ids: group.map((row) => row.id), reason });
        } catch (caught) {
          // A reason the server refuses is refused at the first batch, before anything was decided: back to the field.
          if (index === 0 && reason !== null && caught instanceof ApiError && caught.status === 400) {
            return { outcome: "refused", error: caught };
          }
          outcome = "failed";
          failure = caught;
          // A busy database means nothing of the request was saved: its rows wait like the ones never sent.
          uncertain = isDatabaseBusy(caught) ? 0 : group.length;
          break;
        }
        handled += group.length;
        totals.decided += decision.decided;
        totals.changed += decision.changed;
        totals.batches++;
        const left = serverSkips(group, decision);
        skipped.push(...left);
        decidedIds.push(...group.map((row) => row.id).filter((id) => !decision.skipped.some((skip) => skip.id === id)));
      }
      skipped.push(...needsLook(notSent));
      setReport(
        reportOf(
          kind,
          totals,
          skipped,
          outcome === "done" ? undefined : { outcome, left: sent.length - handled - uncertain, uncertain, error: failure },
        ),
      );
      onDecided(decidedIds, skipped.map(({ row }) => row.id));
      // No batch is left: the dialog stops offering Stop and says that the lists are being refreshed.
      control.onProgress({ sent: handled, of: sent.length, batch: groups.length, batches: groups.length, done: true });
      setRefreshing(true);
      await refreshWithPatience(() => refreshAfterDecision(queryClient));
      return { outcome, error: failure };
    } finally {
      setRefreshing(false);
      setRunningBatches(false);
      running.current = false;
    }
  }

  return {
    decide,
    decideRun,
    busy: mutation.isPending || refreshing || runningBatches,
    error,
    clearError: () => setError(null),
    report,
    dismissReport: () => setReport(null),
  };
}
