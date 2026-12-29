import { describe, expect, test } from "vitest";
import { asset, inheritedOwner, ownerRef } from "../test/assetFixtures";
import { inheritedInEffect, ownerInEffect } from "./ownerInEffect";

const own = ownerRef({ id: 1, name: "By hand" });
const toadieOwner = { owner: ownerRef({ id: 2, name: "From Toadie" }), team: { identifier: "squad", title: "Squad" } };
const above = inheritedOwner({}, { id: 3, name: "Above" });

describe("the owner in effect", () => {
  test("is the one set by hand, else Toadie's, else the one from above", () => {
    expect(ownerInEffect(asset({ owner: own, toadieOwner, inheritedOwner: above }))?.name).toBe("By hand");
    expect(ownerInEffect(asset({ toadieOwner, inheritedOwner: above }))?.name).toBe("From Toadie");
    expect(ownerInEffect(asset({ inheritedOwner: above }))?.name).toBe("Above");
    expect(ownerInEffect(asset())).toBeNull();
  });

  test("is from above only where the asset has none of its own, by hand or from Toadie", () => {
    expect(inheritedInEffect(asset({ inheritedOwner: above }))).toBe(above);
    expect(inheritedInEffect(asset({ owner: own, inheritedOwner: above }))).toBeNull();
    expect(inheritedInEffect(asset({ toadieOwner, inheritedOwner: above }))).toBeNull();
    expect(inheritedInEffect(asset())).toBeNull();
  });
});
