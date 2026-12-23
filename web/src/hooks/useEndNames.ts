import { useState } from "react";
import type { LineagePaths } from "../api/lineage";
import { endPaths } from "../utils/lineagePaths";

type Names = { answer: LineagePaths | undefined; byId: ReadonlyMap<number, string> };

/**
 * The names of the ends of paths, by id, from every answer seen and every option picked: a chosen end keeps its name while the
 * next answer is on its way and after a read that failed. Only ever the name of that id; the newest one wins. Kept in state and
 * brought up to date while rendering, so that a name is there in the render that brings its answer.
 */
export function useEndNames(answer: LineagePaths | undefined) {
  const [names, setNames] = useState<Names>({ answer: undefined, byId: new Map() });
  if (answer && answer !== names.answer) {
    setNames({ answer, byId: new Map([...names.byId, ...endPaths(answer)]) });
  }
  return {
    nameOf: (id: number) => names.byId.get(id),
    remember: (id: number, name: string) => setNames((current) => ({ ...current, byId: new Map(current.byId).set(id, name) })),
  };
}
