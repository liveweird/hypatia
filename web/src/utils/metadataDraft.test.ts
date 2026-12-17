import { describe, expect, test } from "vitest";
import { asset, ownerRef } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { changed, draftOf, rebase } from "./metadataDraft";

describe("rebase", () => {
  const start = draftOf(asset({ revision: 4, description: "old", originNote: "note" }));

  test("a field that was not typed takes the newer value, one that was keeps what was typed", () => {
    const typed = { ...start, description: "mine" };
    const fresh = draftOf(
      asset({
        revision: 5,
        description: "theirs",
        originNote: "their note",
        origin: "CALCULATED",
        owner: ownerRef(),
        classifications: [classificationRef()],
      }),
    );

    expect(rebase(typed, start, fresh)).toEqual({ ...fresh, description: "mine" });
  });

  test("the classifications and the owner are fields like the rest", () => {
    const typed = { ...start, classificationIds: ["2"], ownerId: "9" };
    const fresh = draftOf(asset({ revision: 5, owner: ownerRef(), classifications: [classificationRef()] }));

    expect(rebase(typed, start, fresh)).toMatchObject({ revision: 5, classificationIds: ["2"], ownerId: "9" });
  });

  test("an untouched draft becomes the newer version, and is then not changed", () => {
    const fresh = draftOf(asset({ revision: 5, description: "theirs", owner: ownerRef() }));

    expect(rebase(start, start, fresh)).toEqual(fresh);
    expect(changed(fresh, fresh)).toBe(false);
  });
});
