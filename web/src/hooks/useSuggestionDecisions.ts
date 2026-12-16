import { useRef, useState } from "react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import {
  approveSuggestions,
  rejectSuggestions,
  type Suggestion,
  type SuggestionDecision,
  type SuggestionSkipReason,
} from "../api/suggestions";
import { refreshAfterDecision } from "../utils/suggestionInvalidation";
import { isReady } from "../utils/suggestionRules";

export type DecisionKind = "approve" | "reject";

/** Why a suggestion was left as it was: the server's reason, or that it was not sent because it needs a closer look. */
type SkipWhy = SuggestionSkipReason | "NEEDS_LOOK";

/** What a decision did, for a person to read until they dismiss it. */
export type DecisionReport = {
  kind: DecisionKind;
  /** How many suggestions were decided. */
  decided: number;
  /** How many assets an approval gave a history line. */
  changed: number;
  /** The ones left as they were, with the row as it was when they were selected. */
  skipped: Array<{ row: Suggestion; why: SkipWhy }>;
};

/** How long a decision waits for the lists to be refreshed before it lets the person go on: the decision itself is made. */
const REFRESH_PATIENCE_MS = 8000;

function reportOf(
  kind: DecisionKind,
  sent: ReadonlyArray<Suggestion>,
  notSent: ReadonlyArray<Suggestion>,
  decision: SuggestionDecision,
): DecisionReport {
  const byId = new Map(sent.map((row) => [row.id, row]));
  return {
    kind,
    decided: decision.decided,
    changed: decision.changed,
    skipped: [
      ...decision.skipped.flatMap(({ id, why }) => {
        const row = byId.get(id);
        return row ? [{ row, why }] : [];
      }),
      ...notSent.map((row) => ({ row, why: "NEEDS_LOOK" as const })),
    ],
  };
}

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
 */
export function useSuggestionDecisions(onDecided: (decided: number[], left: number[]) => void) {
  const queryClient = useQueryClient();
  const [report, setReport] = useState<DecisionReport | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [refreshing, setRefreshing] = useState(false);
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
      const next = reportOf(kind, sent, notSent, decision);
      setReport(next);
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

  return {
    decide,
    busy: mutation.isPending || refreshing,
    error,
    clearError: () => setError(null),
    report,
    dismissReport: () => setReport(null),
  };
}
