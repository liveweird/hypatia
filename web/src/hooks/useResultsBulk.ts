import { useState } from "react";
import { useIsMutating, useMutation, useMutationState, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { bulkUpdateAssetMetadata } from "../api/assets";
import { ApiError, ownsCurrentSession, sessionBoundary } from "../api/http";
import { createLineageExemption } from "../api/lineageChecks";
import { invalidateAfterAssetChange } from "../utils/assetInvalidation";
import { isDatabaseBusy } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import { useModalTarget } from "./useModalTarget";

/** A ticked row of the results to check, as far as a request and a message need it. `key` is the row's own (`fromId:toId:classificationId`). */
export type PickedResult = { key: string; fromId: number; toId: number; classificationId: number; name: string };

/** Which rows, by their keys. */
type Settled = (key: string) => boolean;

/** Where marking ended early: what was answered, and the classification it was at. */
export type MarkFailure = { error: unknown; name: string };
/** Where the decisions ended early: what was answered, and after how many of the rows. */
export type DecisionStop = { error: unknown; done: number; count: number };

/**
 * What a run did and did not: the rows it settled, how many it found with nothing left to decide, and what ended it early.
 */
export type RunReport = { settled: Settled; skipped: number } & (
  | { kind: "mark"; failure: MarkFailure | null }
  | { kind: "decide"; failure: DecisionStop | null }
);

type Run = { kind: "mark"; rows: ReadonlyArray<PickedResult> } | { kind: "decide"; rows: ReadonlyArray<PickedResult>; note: string | null };

/** Every run is under this key: so that a page that was left and opened again knows that one is going, and how one ended. */
const RUN_KEY = ["lineageChecks", "bulkRun"];

const NONE: ReadonlySet<string> = new Set();

/** A mark settles every row of its result for that classification, from whatever source. */
export function rowsOfMarked(marked: ReadonlyArray<{ toId: number; classificationId: number }>): Settled {
  const results = new Set(marked.map((row) => `${row.toId}:${row.classificationId}`));
  return (key) => results.has(key.slice(key.indexOf(":") + 1));
}

/**
 * The rows ticked on the list: only rows that are on screen, so that nothing is settled unseen. [view] names what the list was asked
 * (which list, the filters, the page and its size) and [shown] are the rows of its answer, or null while it has none of its own.
 * Asking something else empties the selection, and going back does not bring it back; what an answer no longer has is unticked.
 */
export function useResultsSelection(view: string, shown: ReadonlyArray<string> | null) {
  const [selection, setSelection] = useState({ view, keys: NONE });
  let keys = selection.view === view ? selection.keys : NONE;
  if (shown !== null && [...keys].some((key) => !shown.includes(key))) keys = new Set(shown.filter((key) => keys.has(key)));
  // Adjusted while rendering, and not in an effect: no frame shows, and no press sends, a row that is not there.
  if (selection.view !== view || keys !== selection.keys) setSelection({ view, keys });
  return {
    keys,
    tick: (ticked: ReadonlyArray<string>, on: boolean) => {
      const next = new Set(keys);
      for (const key of ticked) {
        if (on) next.add(key);
        else next.delete(key);
      }
      setSelection({ view, keys: next });
    },
    /** What has been settled is not selected any more, also where reading the list again has failed. */
    untick: (gone: Settled) =>
      setSelection((current) => ({ view: current.view, keys: new Set([...current.keys].filter((key) => !gone(key))) })),
    clear: () => setSelection({ view, keys: NONE }),
  };
}

/** The rows of each classification: the bulk edit of assets would put every classification it is given on every asset. */
function byClassification(rows: ReadonlyArray<PickedResult>) {
  const groups = new Map<number, [PickedResult, ...PickedResult[]]>();
  for (const row of rows) {
    const group = groups.get(row.classificationId);
    if (group) group.push(row);
    else groups.set(row.classificationId, [row]);
  }
  return [...groups.values()];
}

/** A decision refused like this is not wanted any more: the row is marked, decided or gone, which leaves nothing to decide. */
const noLongerSo = (error: unknown) =>
  error instanceof ApiError && (error.status === 404 || error.status === 409) && !isDatabaseBusy(error);

/**
 * Marks the result of every row with the row's classification: one request for each classification. A request that fails ends it.
 * `added` counts the classifications put on a column: the answer counts the assets that changed, and does not say which, so the
 * columns that got one of two classifications cannot be told from those that got both.
 */
async function markRows(rows: ReadonlyArray<PickedResult>, ours: () => boolean) {
  let added = 0;
  const marked: PickedResult[] = [];
  let failure: MarkFailure | null = null;
  for (const group of byClassification(rows)) {
    if (!ours()) break;
    try {
      const answer = await bulkUpdateAssetMetadata({
        assetIds: [...new Set(group.map((row) => row.toId))],
        addClassificationIds: [group[0].classificationId],
      });
      added += answer.changed;
      marked.push(...group);
    } catch (error) {
      failure = { error, name: group[0].name };
      break;
    }
  }
  return { added, settled: rowsOfMarked(marked), failure };
}

/**
 * Says of every row that its result does not need the classification, with one reason: a request for each, in the order of the list,
 * each standing by itself. A row with nothing left to decide is counted and passed over; any other refusal or failure ends it.
 */
async function decideRows(rows: ReadonlyArray<PickedResult>, note: string | null, ours: () => boolean, onProgress: (done: number) => void) {
  const handled = new Set<string>();
  let skipped = 0;
  let failure: DecisionStop | null = null;
  for (const { key, fromId, toId, classificationId } of rows) {
    if (!ours()) break;
    try {
      await createLineageExemption({ fromId, toId, classificationId, note });
    } catch (error) {
      if (!noLongerSo(error)) {
        failure = { error, done: handled.size, count: rows.length };
        break;
      }
      skipped += 1;
    }
    handled.add(key);
    onProgress(handled.size);
  }
  return { decided: handled.size - skipped, skipped, settled: (key: string) => handled.has(key), failure };
}

/**
 * Settling several rows at once, with the dialogs that ask first. One run at a time and one request after another; what is shown is
 * read again once, at the end of the run, as only a few reads of the list are answered at a time. A run is a mutation: it goes on
 * when the page is left, a page opened again waits for it, and what ended it with nobody there is kept for that page (`away`). It
 * does not go on when the person who confirmed it has signed out: the rest would be sent, and told, in the name of whoever signed in
 * next. A dialog's target is how many rows it was opened for.
 */
export function useResultsBulk() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const marking = useModalTarget<number>();
  const deciding = useModalTarget<number>();
  const [markFailure, setMarkFailure] = useState<MarkFailure | null>(null);
  const [progress, setProgress] = useState<{ done: number; count: number } | null>(null);
  const [stopped, setStopped] = useState<DecisionStop | null>(null);
  /** How many rows the decisions found with nothing left to decide, until the person has read it. */
  const [left, setLeft] = useState(0);
  const running = useIsMutating({ mutationKey: RUN_KEY }) > 0;

  const run = useMutation({
    mutationKey: RUN_KEY,
    // Kept until a page has said how it ended.
    gcTime: Infinity,
    // Without a network it fails as any request does, rather than wait for one with the dialog open.
    networkMode: "always",
    mutationFn: async (asked: Run): Promise<RunReport> => {
      const owner = sessionBoundary();
      const ours = () => ownsCurrentSession(owner);
      if (asked.kind === "mark") {
        const { added, settled, failure } = await markRows(asked.rows, ours);
        if (!ours()) return { kind: "mark", settled, skipped: 0, failure: null };
        await invalidateAfterAssetChange(queryClient);
        // A result that was marked already is a success too.
        if (added > 0 || failure === null) showSuccessToast(t("lineage.checks.bulk.added", { count: added }));
        return { kind: "mark", settled, skipped: 0, failure };
      }
      const count = asked.rows.length;
      setProgress({ done: 0, count });
      const { decided, ...report } = await decideRows(asked.rows, asked.note, ours, (done) => setProgress({ done, count }));
      if (!ours()) return { kind: "decide", settled: report.settled, skipped: 0, failure: null };
      await invalidateAfterAssetChange(queryClient);
      if (decided > 0) showSuccessToast(t("lineage.checks.bulk.decided", { count: decided }));
      return { kind: "decide", ...report };
    },
  });
  const ended = useMutationState({
    filters: { mutationKey: RUN_KEY, status: "success" },
    select: (mutation) => mutation,
  });

  /** [done] is told of the run only while this page is there, and then nothing of it is kept for another. */
  function start(asked: Run, done: (report: RunReport) => void) {
    // Asked of the cache and not of a render: a second press comes before one does.
    if (queryClient.isMutating({ mutationKey: RUN_KEY }) > 0) return;
    // Nothing is selected while a dialog fades out after its run.
    if (asked.rows.length === 0) {
      marking.close();
      deciding.close();
      return;
    }
    setMarkFailure(null);
    setStopped(null);
    run.mutate(asked, {
      onSuccess: (report) => {
        const cache = queryClient.getMutationCache();
        for (const mutation of cache.findAll({ mutationKey: RUN_KEY })) if (mutation.state.data === report) cache.remove(mutation);
        done(report);
      },
    });
  }

  return {
    running,
    marking,
    markFailure,
    openMark: (count: number) => {
      setMarkFailure(null);
      setLeft(0);
      marking.open(count);
    },
    mark: (rows: ReadonlyArray<PickedResult>, settle: (settled: Settled) => void) =>
      start({ kind: "mark", rows }, (report) => {
        settle(report.settled);
        if (report.failure === null) marking.close();
        else if (report.kind === "mark") setMarkFailure(report.failure);
      }),
    deciding,
    progress,
    stopped,
    openDecision: (count: number) => {
      setStopped(null);
      setLeft(0);
      deciding.open(count);
    },
    decide: (rows: ReadonlyArray<PickedResult>, note: string | null, settle: (settled: Settled) => void) =>
      start({ kind: "decide", rows, note }, (report) => {
        // Added to what an earlier try of this dialog passed over, which the dialog has kept from being read.
        setLeft((before) => before + report.skipped);
        settle(report.settled);
        if (report.failure === null) deciding.close();
        else if (report.kind === "decide") setStopped(report.failure);
      }),
    left,
    dismissLeft: () => setLeft(0),
    /** The runs that ended with nobody there to say it, and have something to say. */
    away: ended.flatMap((mutation) => {
      const report = mutation.state.data as RunReport | undefined;
      if (!report || (report.failure === null && report.skipped === 0)) return [];
      return [{ id: mutation.mutationId, report, dismiss: () => queryClient.getMutationCache().remove(mutation) }];
    }),
  };
}
