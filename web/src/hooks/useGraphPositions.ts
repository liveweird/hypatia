// Reading and saving where the person put the boxes of the graph. Ported from Toadie's `useGraphLayout.ts`, adapted from one
// document to rows: only the boxes that changed are sent, and "back to automatic" is a request of its own.

import { useSyncExternalStore } from "react";
import { useQueryClient, type QueryClient } from "@tanstack/react-query";
import type { GraphLevel } from "../api/graph";
import { forgetGraphPositions, getGraphPositions, keepGraphPositions, type KeptGraphPosition } from "../api/graphPositions";
import { getSessionFamilyId, getUserId } from "../api/session";
import { subscribeAuthLifecycle } from "../auth";
import { GRAPH_POSITIONS_FORGET_MAX, GRAPH_POSITIONS_PER_SAVE } from "../utils/limits";

const SAVE_DEBOUNCE_MS = 600;
/** The first part of the cache anchor's key. Not under `graph`: an import or a change of an asset must not move the picture. */
const CONTROLLER_KEY = "graphPositionsController";

type State = {
  /** Nothing may be moved or reset until it is `ready`: a drop must not overwrite an arrangement the screen has not seen. */
  phase: "loading" | "ready" | "loadError";
  /** By asset id, everything kept at the level, unsaved moves included. A new map at every change. */
  positions: ReadonlyMap<number, KeptGraphPosition>;
  loadError: unknown;
  /** A save or a reset that failed; nothing is sent again until `retrySave` (a new reset is sent all the same). */
  saveError: unknown;
  /** Counts the resets, so that a canvas can tell one from a drop and lay out again. */
  resets: number;
};

const NO_POSITIONS: ReadonlyMap<number, KeptGraphPosition> = new Map();
const INITIAL: State = { phase: "loading", positions: NO_POSITIONS, loadError: null, saveError: null, resets: 0 };
const NOTHING = () => {};
const EMPTY_SUBSCRIBE = () => NOTHING;
const emptySnapshot = () => INITIAL;

/** One per person and level, kept while it has something to send and dropped when the login is. */
class GraphPositionsController {
  private readonly queryClient: QueryClient;
  private readonly userId: number;
  private readonly level: GraphLevel;
  private readonly sessionFamilyId = getSessionFamilyId();
  private readonly unsubscribeAuth: () => void;
  private readonly listeners = new Set<() => void>();
  // Its own object, never the shared one: React keeps a page's old subscription when the snapshot after a change of
  // controller is the one it has already drawn, and the new controller would never read.
  private snapshot: State = { ...INITIAL };
  /** Assets whose position the server does not have yet. */
  private readonly unsaved = new Set<number>();
  /** Databases a reset has still to be sent for. */
  private readonly forgetting = new Set<number>();
  /** Who is to be told once the server has the positions of these assets. */
  private readonly awaited = new Set<{ ids: number[]; saved: () => void }>();
  private saveFailure: unknown = null;
  private resetFailure: unknown = null;
  private loading = false;
  private sending = false;
  private timer: number | undefined;
  private cleanupTimer: number | undefined;
  private disposed = false;

  constructor(queryClient: QueryClient, userId: number, level: GraphLevel) {
    this.queryClient = queryClient;
    this.userId = userId;
    this.level = level;
    // Sign-in, sign-out and a definitive refusal of the session; not a refreshed token.
    this.unsubscribeAuth = subscribeAuthLifecycle(() => this.removeAnchor());
  }

  readonly getSnapshot = (): State => this.snapshot;

  readonly subscribe = (listener: () => void): (() => void) => {
    window.clearTimeout(this.cleanupTimer);
    this.listeners.add(listener);
    this.load();
    return () => {
      this.listeners.delete(listener);
      this.scheduleCleanup();
    };
  };

  readonly keep = (entries: ReadonlyArray<KeptGraphPosition>, saved?: () => void): void => {
    if (this.disposed || this.snapshot.phase !== "ready") return;
    const positions = new Map(this.snapshot.positions);
    let changed = false;
    for (const entry of entries) {
      const had = positions.get(entry.assetId);
      if (had && had.x === entry.x && had.y === entry.y) continue;
      positions.set(entry.assetId, entry);
      this.unsaved.add(entry.assetId);
      changed = true;
    }
    if (!changed) return;
    if (saved) this.awaited.add({ ids: entries.map((entry) => entry.assetId), saved });
    this.publish({ positions });
    // A failed save waits for Retry; what is moved meanwhile goes with it.
    if (this.saveFailure !== null) return;
    this.stopDebounce();
    this.timer = window.setTimeout(() => {
      this.timer = undefined;
      this.pump();
    }, SAVE_DEBOUNCE_MS);
  };

  readonly reset = (databaseIds: ReadonlyArray<number>): void => {
    if (this.disposed || this.snapshot.phase !== "ready" || databaseIds.length === 0) return;
    const forgotten = new Set(databaseIds);
    const positions = new Map(this.snapshot.positions);
    for (const place of this.snapshot.positions.values()) {
      if (!forgotten.has(place.databaseId)) continue;
      positions.delete(place.assetId);
      // Whatever was waiting to be saved of it must not bring the arrangement back.
      this.unsaved.delete(place.assetId);
    }
    for (const id of forgotten) this.forgetting.add(id);
    for (const waiting of this.awaited) if (waiting.ids.some((id) => !positions.has(id))) this.awaited.delete(waiting);
    this.resetFailure = null;
    if (this.unsaved.size === 0) {
      this.stopDebounce();
      this.saveFailure = null;
    }
    this.publish({ positions, resets: this.snapshot.resets + 1 });
    this.pump();
  };

  readonly retryLoad = (): void => {
    if (this.disposed || this.snapshot.phase !== "loadError") return;
    this.publish({ phase: "loading", loadError: null });
    this.load();
  };

  readonly retrySave = (): void => {
    if (this.disposed || this.snapshot.saveError === null) return;
    this.saveFailure = null;
    this.resetFailure = null;
    this.stopDebounce();
    this.publish({});
    this.pump();
  };

  dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    this.stopDebounce();
    window.clearTimeout(this.cleanupTimer);
    // A mounted page can outlive the anchor: woken, it renders again and takes the controller of the login there is now.
    // A new object, or a page that was still loading would see no change.
    this.snapshot = { ...INITIAL };
    this.emit();
    this.listeners.clear();
    this.unsubscribeAuth();
  }

  private load(): void {
    if (this.disposed || this.loading || this.snapshot.phase !== "loading") return;
    if (!this.sameSession()) {
      this.removeAnchor();
      return;
    }
    this.loading = true;
    getGraphPositions(this.level)
      .then(
        (response) => {
          if (this.disposed) return;
          if (!this.sameSession()) this.removeAnchor();
          else this.publish({ phase: "ready", positions: new Map(response.positions.map((place) => [place.assetId, place])) });
        },
        (error: unknown) => {
          if (this.disposed) return;
          if (!this.sameSession()) this.removeAnchor();
          else this.publish({ phase: "loadError", loadError: error });
        },
      )
      .finally(() => {
        this.loading = false;
        this.scheduleCleanup();
      });
  }

  /** Sends what is next, one request at a time: a reset before any save, and a save only when the moving has paused. */
  private pump(): void {
    if (this.disposed || this.sending) return;
    if (!this.sameSession()) {
      this.removeAnchor();
      return;
    }
    if (this.forgetting.size > 0) {
      if (this.resetFailure === null) this.sendReset();
    } else if (this.saveFailure === null && this.timer === undefined && this.unsaved.size > 0) {
      this.sendSave();
    }
  }

  private sendReset(): void {
    const ids = [...this.forgetting].slice(0, GRAPH_POSITIONS_FORGET_MAX);
    this.send(
      forgetGraphPositions(this.level, ids),
      () => {
        for (const id of ids) this.forgetting.delete(id);
      },
      (error) => {
        this.resetFailure = error;
      },
    );
  }

  private sendSave(): void {
    const sent = [...this.unsaved].slice(0, GRAPH_POSITIONS_PER_SAVE).flatMap((id) => this.snapshot.positions.get(id) ?? []);
    this.send(
      keepGraphPositions(
        this.level,
        sent.map(({ assetId, x, y }) => ({ assetId, x, y })),
      ),
      () => {
        // One moved again since it was sent is another object and stays unsaved: the newer place is sent next.
        for (const place of sent) if (this.snapshot.positions.get(place.assetId) === place) this.unsaved.delete(place.assetId);
        this.tell();
      },
      (error) => {
        // A reset may have taken everything back meanwhile: then there is nothing to try again.
        if (this.unsaved.size === 0) return;
        this.saveFailure = error;
        this.stopDebounce();
      },
    );
  }

  private tell(): void {
    for (const waiting of this.awaited) {
      if (waiting.ids.some((id) => this.unsaved.has(id))) continue;
      this.awaited.delete(waiting);
      waiting.saved();
    }
  }

  private send(request: Promise<void>, done: () => void, failed: (error: unknown) => void): void {
    this.sending = true;
    request
      .then(done, (error: unknown) => {
        if (!this.disposed) failed(error);
      })
      .finally(() => {
        this.sending = false;
        if (this.disposed) return;
        this.publish({});
        // After a failure too: a reset that was waiting behind a failed save still goes.
        this.pump();
        this.scheduleCleanup();
      });
  }

  private publish(change: Partial<State>): void {
    const next = { ...this.snapshot, ...change, saveError: this.resetFailure ?? this.saveFailure };
    const keys = Object.keys(next) as (keyof State)[];
    if (keys.every((key) => next[key] === this.snapshot[key])) return;
    this.snapshot = next;
    this.emit();
  }

  private emit(): void {
    for (const listener of this.listeners) listener();
  }

  private stopDebounce(): void {
    window.clearTimeout(this.timer);
    this.timer = undefined;
  }

  private sameSession(): boolean {
    if (getUserId() !== this.userId) return false;
    // A token without a session id (the tests' own) still leaves the accounts apart.
    return this.sessionFamilyId === null || getSessionFamilyId() === this.sessionFamilyId;
  }

  private settled(): boolean {
    return (
      this.snapshot.phase === "ready" &&
      this.snapshot.saveError === null &&
      !this.loading &&
      !this.sending &&
      this.timer === undefined &&
      this.unsaved.size === 0 &&
      this.forgetting.size === 0
    );
  }

  /** Unmounted with nothing left to do, it goes, so that the next visit reads again what another tab may have moved. */
  private scheduleCleanup(): void {
    if (this.listeners.size > 0 || this.disposed) return;
    window.clearTimeout(this.cleanupTimer);
    this.cleanupTimer = window.setTimeout(() => {
      if (this.listeners.size === 0 && this.settled()) this.removeAnchor();
    }, 0);
  }

  private removeAnchor(): void {
    this.queryClient.removeQueries({ queryKey: [CONTROLLER_KEY, this.userId, this.level], exact: true });
  }
}

const controllers = new WeakMap<QueryClient, Map<string, GraphPositionsController>>();

/** The controllers of a query client. Each lives as long as its anchor in the cache, so clearing the cache discards it. */
function controllersOf(queryClient: QueryClient): Map<string, GraphPositionsController> {
  const existing = controllers.get(queryClient);
  if (existing) return existing;
  const map = new Map<string, GraphPositionsController>();
  controllers.set(queryClient, map);
  queryClient.getQueryCache().subscribe((event) => {
    const [name, userId, level] = event.query.queryKey;
    if (event.type !== "removed" || name !== CONTROLLER_KEY) return;
    const key = `${String(userId)}:${String(level)}`;
    const controller = map.get(key);
    map.delete(key);
    controller?.dispose();
  });
  return map;
}

function controllerFor(queryClient: QueryClient, userId: number, level: GraphLevel): GraphPositionsController {
  const map = controllersOf(queryClient);
  const key = `${userId}:${level}`;
  let controller = map.get(key);
  if (!controller) {
    controller = new GraphPositionsController(queryClient, userId, level);
    map.set(key, controller);
    queryClient.setQueryDefaults([CONTROLLER_KEY, userId, level], { gcTime: Infinity });
    queryClient.setQueryData([CONTROLLER_KEY, userId, level], true);
  }
  return controller;
}

/**
 * The signed-in person's positions at `level`, and the ways to change them. `keep` takes what `toKeep` answers, and calls
 * `saved` once the server has them; it and `reset` do nothing until `phase` is `ready`. What is moved is saved even after the page or the level is left. Without a level
 * (a picture that is not arranged) nothing is read.
 */
export function useGraphPositions(level: GraphLevel | null) {
  const queryClient = useQueryClient();
  const userId = getUserId();
  const controller = userId === null || level === null ? null : controllerFor(queryClient, userId, level);
  const state = useSyncExternalStore(controller?.subscribe ?? EMPTY_SUBSCRIBE, controller?.getSnapshot ?? emptySnapshot);
  return {
    ...state,
    keep: controller?.keep ?? NOTHING,
    reset: controller?.reset ?? NOTHING,
    retryLoad: controller?.retryLoad ?? NOTHING,
    retrySave: controller?.retrySave ?? NOTHING,
  };
}
