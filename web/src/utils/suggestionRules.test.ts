import { describe, expect, test } from "vitest";
import { ownerRef, ref } from "../test/assetFixtures";
import { decidingText } from "../api/suggestions";
import { referenceSuggestion, suggestedReference, suggestion } from "../test/suggestionFixtures";
import {
  canChangeOwner,
  canEdit,
  canForce,
  changeLabelKey,
  conditionHintKey,
  isReady,
  linkAsItIs,
  ownerEffectOf,
  ownerRisks,
  qualifiedName,
  skipReasonKey,
  toadieOwnerPassedOver,
} from "./suggestionRules";

describe("what a person may do with a suggestion", () => {
  test("only an OK or an already-so suggestion is ready for bulk approval", () => {
    expect(isReady(suggestion({ condition: "OK" }))).toBe(true);
    expect(isReady(suggestion({ condition: "ALREADY_SO" }))).toBe(true);
    for (const condition of ["CHANGED_SINCE", "REJECTED_BEFORE", "RIVAL", "ASSET_REMOVED", "CLASSIFICATION_GONE", "OWNER_GONE", null] as const) {
      expect(isReady(suggestion({ condition }))).toBe(false);
    }
  });

  test("force passes what the contract lets it pass, and never a link to a removed end or a reference of a removed asset", () => {
    for (const condition of ["CHANGED_SINCE", "REJECTED_BEFORE", "RIVAL", "ASSET_REMOVED"] as const) {
      expect(canForce(suggestion({ condition }))).toBe(true);
    }
    for (const condition of ["OK", "ALREADY_SO", "CLASSIFICATION_GONE", "OWNER_GONE", null] as const) {
      expect(canForce(suggestion({ condition }))).toBe(false);
    }
    expect(canForce(suggestion({ kind: "LINK", action: "ADD", condition: "ASSET_REMOVED" }))).toBe(false);
    expect(canForce(suggestion({ kind: "LINK", action: "ADD", condition: "RIVAL" }))).toBe(true);
    expect(canForce(suggestion({ kind: "REFERENCE", action: "ADD", condition: "ASSET_REMOVED" }))).toBe(false);
    expect(canForce(suggestion({ kind: "REFERENCE", action: "REMOVE", condition: "CHANGED_SINCE" }))).toBe(true);
  });

  test("a description, an origin note and an origin to set can be edited, a clearing and a classification cannot", () => {
    expect(canEdit(suggestion({ kind: "DESCRIPTION", action: "SET" }))).toBe(true);
    expect(canEdit(suggestion({ kind: "ORIGIN_NOTE", action: "SET" }))).toBe(true);
    expect(canEdit(suggestion({ kind: "ORIGIN", action: "SET" }))).toBe(true);
    expect(canEdit(suggestion({ kind: "DESCRIPTION", action: "CLEAR" }))).toBe(false);
    expect(canEdit(suggestion({ kind: "CLASSIFICATION", action: "ADD" }))).toBe(false);
  });

  test("an owner to set can be edited (another owner picked), taking one away cannot", () => {
    expect(canEdit(suggestion({ kind: "OWNER", action: "SET" }))).toBe(true);
    expect(canEdit(suggestion({ kind: "OWNER", action: "CLEAR" }))).toBe(false);
  });

  test("only a derived link to add can be edited (its transformation)", () => {
    expect(canEdit(suggestion({ kind: "LINK", action: "ADD", linkKind: "DERIVED_FROM" }))).toBe(true);
    expect(canEdit(suggestion({ kind: "LINK", action: "ADD", linkKind: "REFERENCES" }))).toBe(false);
    expect(canEdit(suggestion({ kind: "LINK", action: "REMOVE", linkKind: "DERIVED_FROM" }))).toBe(false);
    expect(canEdit(suggestion({ kind: "LINK", action: "CHANGE", linkKind: "DERIVED_FROM" }))).toBe(true);
    expect(canEdit(suggestion({ kind: "LINK", action: "CHANGE", linkKind: "REFERENCES" }))).toBe(false);
  });

  test("a change has its words, and a column is named with its table", () => {
    expect(changeLabelKey({ kind: "DESCRIPTION", action: "SET" })).toBe("suggestions.change.descriptionSet");
    expect(changeLabelKey({ kind: "LINK", action: "REMOVE" })).toBe("suggestions.change.linkRemove");
    expect(changeLabelKey({ kind: "LINK", action: "CHANGE" })).toBe("suggestions.change.linkChange");
    expect(changeLabelKey({ kind: "OWNER", action: "SET" })).toBe("suggestions.change.ownerSet");
    expect(changeLabelKey({ kind: "OWNER", action: "CLEAR" })).toBe("suggestions.change.ownerClear");
    expect(qualifiedName(suggestion())).toBe("customers.email");
    expect(qualifiedName({ asset: ref({ name: "orders" }), table: null })).toBe("orders");
  });
});

describe("what a correction is compared with", () => {
  const now = { text: "Old note", origin: null, owner: null, transformation: null, toadieOwner: null };
  const nothing = { text: null, origin: null, owner: null, transformation: null, toadieOwner: null };
  const row = suggestion({ kind: "LINK", action: "CHANGE", linkKind: "DERIVED_FROM", text: "New note", current: now });

  test("the link's values, only while it waits and the link can be read", () => {
    expect(linkAsItIs(row)).toBe(now);
    expect(linkAsItIs({ ...row, condition: "ASSET_REMOVED" })).toBe(now);
    expect(linkAsItIs({ ...row, condition: "ASSET_REMOVED", current: nothing })).toBeNull();
    expect(linkAsItIs({ ...row, condition: "LINK_GONE", current: nothing })).toBeNull();
    expect(linkAsItIs({ ...row, status: "APPROVED", condition: null })).toBeNull();
    expect(linkAsItIs({ ...row, current: nothing })).toBe(nothing);
  });

  test("a note that stays as it is is not a text to read before deciding", () => {
    expect(decidingText(row)).toBe("New note");
    expect(decidingText({ ...row, text: "Old note" })).toBeNull();
    // a note that would be deleted is the text to read; where there was none, there is nothing to read
    expect(decidingText({ ...row, text: null })).toBe("Old note");
    expect(decidingText({ ...row, text: null, current: nothing })).toBeNull();
    expect(decidingText({ ...row, text: null, condition: "LINK_GONE", current: nothing })).toBeNull();
    expect(decidingText({ ...row, text: "Old note", condition: "LINK_GONE", current: nothing })).toBe("Old note");
    expect(decidingText({ ...row, action: "ADD", text: "Old note" })).toBe("Old note");
  });

  test("of a suggested and a replaced note, the one that is cut off is what there is to read", () => {
    const long = "A note somebody wrote by hand. ".repeat(20);
    expect(decidingText({ ...row, text: "Short.", current: { ...now, text: long } })).toBe(long);
    expect(decidingText({ ...row, text: `${long}Suggested.` })).toBe(`${long}Suggested.`);
  });
});

describe("a link to remove", () => {
  const current = { text: "Old note", origin: null, owner: null, transformation: null, toadieOwner: null };
  const row = suggestion({ kind: "LINK", action: "REMOVE", linkKind: "DERIVED_FROM", text: null, current });

  test("is read by the note that would go with it, while it waits and the link is there", () => {
    expect(decidingText(row)).toBe("Old note");
    expect(decidingText({ ...row, condition: "CHANGED_SINCE" })).toBe("Old note");
    expect(decidingText({ ...row, current: { ...current, text: null } })).toBeNull();
    expect(decidingText({ ...row, condition: "ALREADY_SO", current: { ...current, text: null } })).toBeNull();
    expect(decidingText({ ...row, status: "REJECTED", condition: null })).toBeNull();
  });
});

describe("a suggested reference to Toadie", () => {
  const owner = ownerRef();
  const row = referenceSuggestion();

  test("has a note to edit only where it is added, and its two actions have words of their own", () => {
    expect(canEdit(row)).toBe(true);
    expect(canEdit({ ...row, action: "REMOVE" })).toBe(false);
    expect(changeLabelKey(row)).toBe("suggestions.change.referenceAdd");
    expect(changeLabelKey({ ...row, action: "REMOVE" })).toBe("suggestions.change.referenceRemove");
  });

  test("is read by the agent's note to add, and by the note a removal would delete", () => {
    expect(decidingText(referenceSuggestion({ text: "why" }))).toBe("why");
    expect(decidingText(row)).toBeNull();
    const current = { text: "a person's", origin: null, owner: null, transformation: null, toadieOwner: null };
    expect(decidingText(referenceSuggestion({ action: "REMOVE", current }))).toBe("a person's");
    expect(decidingText(referenceSuggestion({ action: "REMOVE" }))).toBeNull();
  });

  test("whose asset is gone is only ever rejected, and says so", () => {
    expect(conditionHintKey(row, "ASSET_REMOVED")).toBe("suggestions.conditionHint.referenceAssetRemoved");
    expect(skipReasonKey(row, "ASSET_REMOVED")).toBe("suggestions.conditionHint.referenceAssetRemoved");
    expect(conditionHintKey(suggestion(), "ASSET_REMOVED")).toBe("suggestions.conditionHint.ASSET_REMOVED");
    expect(skipReasonKey(suggestion(), "ASSET_REMOVED")).toBe("suggestions.skip.ASSET_REMOVED");
  });

  test("explains a change since, and a full asset, in its own words", () => {
    expect(conditionHintKey(row, "CHANGED_SINCE")).toBe("suggestions.conditionHint.referenceChanged");
    expect(conditionHintKey(row, "RIVAL")).toBe("suggestions.conditionHint.RIVAL");
    expect(conditionHintKey(suggestion(), "CHANGED_SINCE")).toBe("suggestions.conditionHint.CHANGED_SINCE");
    expect(skipReasonKey(row, "LIMIT")).toBe("suggestions.approve.error.referenceLimit");
    expect(skipReasonKey(row, "NEEDS_LOOK")).toBe("suggestions.skip.NEEDS_LOOK");
    expect(skipReasonKey(suggestion(), "LIMIT")).toBe("suggestions.skip.LIMIT");
  });

  test("has nothing to say about owners where nothing changes", () => {
    const same = { toadieOwnerNow: null, toadieOwnerThen: null };
    for (const ownerEffect of [null, same]) {
      expect(ownerEffectOf(referenceSuggestion({ reference: suggestedReference({ ownerEffect }) }))).toBeNull();
    }
    expect(ownerEffectOf(suggestion())).toBeNull();
    expect(canChangeOwner(row)).toBe(false);
  });

  test("an owner set by hand takes the change away from the bulk warning", () => {
    const reference = suggestedReference({ ownerEffect: { toadieOwnerNow: null, toadieOwnerThen: owner } });
    expect(canChangeOwner(referenceSuggestion({ reference }))).toBe(true);
    const current = { text: null, origin: null, owner, transformation: null, toadieOwner: null };
    expect(canChangeOwner(referenceSuggestion({ reference, current }))).toBe(false);
  });
});

describe("a SAME addition while Toadie is not read", () => {
  const reference = suggestedReference({ toadieState: "NOT_READ" });
  const row = referenceSuggestion({ reference });
  const hand = { text: null, origin: null, owner: ownerRef(), transformation: null, toadieOwner: null };

  test("says that an owner can follow", () => {
    expect(ownerEffectOf(row)?.key).toBe("suggestions.reference.ownerOnceRead");
    // the warning of several rows counts only what is worked out
    expect(canChangeOwner(row)).toBe(false);
  });

  test.each([
    ["an owner set by hand stays", { current: hand }],
    ["it is already so", { condition: "ALREADY_SO" as const }],
    ["the asset is gone", { condition: "ASSET_REMOVED" as const }],
    ["it is decided", { status: "APPROVED" as const }],
    ["it removes", { action: "REMOVE" as const }],
    ["the reference is a use", { reference: suggestedReference({ toadieState: "NOT_READ", kind: "USED_BY" }) }],
    ["the entity was looked up", { reference: suggestedReference({ toadieState: "UNKNOWN" }) }],
  ])("says nothing where %s", (_case, overrides) => {
    expect(ownerEffectOf({ ...row, ...overrides })).toBeNull();
  });
});

describe("what several approvals can do to owners", () => {
  const owner = ownerRef();
  const on = (id: number) => ref({ id, kind: "TABLE", name: `t${id}`, path: `billing.public.t${id}` });
  const same = (id: number, asset: number, overrides: Parameters<typeof referenceSuggestion>[0] = {}) =>
    referenceSuggestion({ id, asset: on(asset), ...overrides });
  const counted = (rows: ReturnType<typeof same>[]) => ownerRisks(rows).together.map(({ asset, count }) => [asset.id, count]);

  test("names the assets that several SAME rows are about, though no row alone changes anything", () => {
    const rows = [same(1, 1, { action: "REMOVE" }), same(2, 1, { action: "REMOVE" }), same(3, 2), suggestion({ id: 4, asset: on(2) })];
    expect(counted(rows)).toEqual([[1, 2]]);
    expect(ownerRisks(rows).changing).toEqual([]);
  });

  test("counts neither a use, nor rows of an asset whose owner was set by hand", () => {
    const usedBy = suggestedReference({ kind: "USED_BY" });
    const hand = { current: { text: null, origin: null, owner, transformation: null, toadieOwner: null } };
    expect(counted([same(1, 1), same(2, 1, { reference: usedBy }), same(3, 2, hand), same(4, 2, hand)])).toEqual([]);
  });

  test("leaves out a row that is already so: approving it writes nothing", () => {
    expect(counted([same(1, 1), same(2, 1, { condition: "ALREADY_SO" })])).toEqual([]);
    expect(counted([same(1, 1), same(2, 1), same(3, 1, { condition: "ALREADY_SO" })])).toEqual([[1, 2]]);
  });

  test("keeps beside them the rows that each on its own would change an owner", () => {
    const reference = suggestedReference({ ownerEffect: { toadieOwnerNow: null, toadieOwnerThen: owner } });
    const rows = [same(1, 1, { reference }), same(2, 1, { reference }), same(3, 2, { reference })];
    expect(counted(rows)).toEqual([[1, 2]]);
    expect(ownerRisks(rows).changing.map((r) => r.id)).toEqual([1, 2, 3]);
  });
});

describe("an owner other than Toadie's", () => {
  const named = ownerRef({ name: "Payments" });
  const other = ownerRef({ id: 4, key: "data", name: "Data platform" });
  const third = ownerRef({ id: 5, key: "core", name: "Core" });
  const at = (owner: typeof named | null, toadieOwner: typeof named | null) => ({
    text: null,
    origin: null,
    owner,
    transformation: null,
    toadieOwner,
  });
  const row = suggestion({ kind: "OWNER", action: "SET", text: null, owner: other, current: at(null, named) });

  test("is passed over by setting another one, the suggested or the picked", () => {
    expect(toadieOwnerPassedOver(row, other.id)).toBe(named);
    expect(toadieOwnerPassedOver(row, third.id)).toBe(named);
    expect(ownerEffectOf(row)).toEqual({ key: "suggestions.owner.toadieDiffers", name: "Payments" });
    expect(ownerEffectOf(row, named.id)).toBeNull();
    expect(ownerEffectOf({ ...row, owner: named })).toBeNull();
    expect(ownerEffectOf({ ...row, owner: named }, other.id)?.name).toBe("Payments");
  });

  test.each([
    ["Toadie names none", { current: at(null, null) }],
    ["the asset has that owner already", { current: at(other, named), condition: "ALREADY_SO" as const }],
    ["the owner was deleted", { condition: "OWNER_GONE" as const }],
    ["it takes the owner away", { action: "CLEAR" as const, owner: null }],
    ["it is about something else", { kind: "DESCRIPTION" as const }],
  ])("makes no question where %s", (_case, overrides) => {
    expect(ownerEffectOf({ ...row, ...overrides })).toBeNull();
    expect(ownerRisks([{ ...row, ...overrides }]).differing).toEqual([]);
  });

  test("is counted only among the rows that an approval writes, whatever else they may do", () => {
    const rows = [
      row,
      { ...row, id: 2, condition: "ALREADY_SO" as const },
      { ...row, id: 3, owner: named },
      { ...row, id: 4, current: at(third, named) },
    ];
    const risks = ownerRisks(rows);
    expect(risks.differing.map(({ row }) => row.id)).toEqual([1, 4]);
    expect([risks.changing, risks.together]).toEqual([[], []]);
  });
});

describe("an owner approved together with a reference of its asset", () => {
  const named = ownerRef({ name: "Payments" });
  const other = ownerRef({ id: 4, key: "data", name: "Data platform" });
  const third = ownerRef({ id: 5, key: "core", name: "Core" });
  const asset = ref({ id: 7, kind: "TABLE", name: "orders", path: "billing.public.orders" });

  type Owner = typeof named | null;

  /** A suggestion to set the owner `set`, where Toadie names `now` and the asset's owner set by hand is `hand`. */
  function setting(set: typeof named, now: Owner, hand: Owner = null) {
    const current = { text: null, origin: null, owner: hand, transformation: null, toadieOwner: now };
    return suggestion({ id: 1, asset, kind: "OWNER", action: "SET", text: null, owner: set, current });
  }

  /** A `SAME` row of the same asset after which Toadie names `then` in place of `now`. */
  function moving(id: number, now: Owner, then: Owner, overrides: Parameters<typeof referenceSuggestion>[0] = {}) {
    const reference = suggestedReference({ ownerEffect: { toadieOwnerNow: now, toadieOwnerThen: then } });
    return referenceSuggestion({ id, asset, reference, ...overrides });
  }

  const differing = (...rows: ReturnType<typeof moving>[]) =>
    ownerRisks(rows).differing.map((entry) => ({ id: entry.row.id, toadie: entry.toadie === "THEN" ? entry.name : entry.toadie }));

  test("is compared with what Toadie will name, not with what it names now", () => {
    expect(differing(setting(other, other), moving(2, other, named))).toEqual([{ id: 1, toadie: "Payments" }]);
    expect(differing(setting(other, null), moving(2, null, named))).toEqual([{ id: 1, toadie: "Payments" }]);
    expect(differing(setting(third, named), moving(2, named, other, { action: "REMOVE" }))).toEqual([{ id: 1, toadie: "Data platform" }]);
  });

  test("says nothing where the two agree, or Toadie will name none", () => {
    expect(differing(setting(other, named), moving(2, named, other))).toEqual([]);
    expect(differing(setting(other, named), moving(2, named, null, { action: "REMOVE" }))).toEqual([]);
  });

  test("is compared also where the asset has an owner set by hand, which the owner row replaces", () => {
    expect(differing(setting(other, other, third), moving(2, other, named))).toEqual([{ id: 1, toadie: "Payments" }]);
    expect(differing(setting(other, named, third), moving(2, named, other))).toEqual([]);
  });

  test.each([
    ["the reference is skipped", { condition: "RIVAL" as const }],
    ["the reference is already there", { condition: "ALREADY_SO" as const }],
    ["the reference is of another asset", { asset: ref({ id: 8 }) }],
    ["the reference changes nothing", { reference: suggestedReference() }],
  ])("stays about now where %s", (_case, overrides) => {
    expect(differing(setting(other, other), moving(2, other, named, overrides))).toEqual([]);
    expect(differing(setting(other, named), moving(2, named, other, overrides))).toEqual([{ id: 1, toadie: "NOW" }]);
  });

  test("may differ where several references change it and any owner Toadie may name is another", () => {
    // the one it names now
    expect(differing(setting(other, named), moving(2, named, other), moving(3, named, other))).toEqual([{ id: 1, toadie: "MAY" }]);
    // one of those it would name after one of them alone, the first or the second
    expect(differing(setting(other, other), moving(2, other, named), moving(3, other, null))).toEqual([{ id: 1, toadie: "MAY" }]);
    expect(differing(setting(other, other), moving(2, other, null), moving(3, other, named))).toEqual([{ id: 1, toadie: "MAY" }]);
    // every one is the suggested owner or none
    expect(differing(setting(other, null), moving(2, null, other), moving(3, null, other))).toEqual([]);
    expect(differing(setting(other, other), moving(2, other, null), moving(3, other, null))).toEqual([]);
    // additions that change nothing alone change nothing together
    const idle = { reference: suggestedReference() };
    expect(differing(setting(other, named), moving(2, null, null, idle), moving(3, null, null, idle))).toEqual([{ id: 1, toadie: "NOW" }]);
  });

  test("may differ where one reference takes the owner and another, without an effect alone, may keep it", () => {
    const gone = moving(2, named, null, { action: "REMOVE" });
    const same = moving(3, null, null, { reference: suggestedReference() });
    expect(differing(setting(other, named), gone, same)).toEqual([{ id: 1, toadie: "MAY" }]);
    expect(differing(setting(other, named, third), same, gone)).toEqual([{ id: 1, toadie: "MAY" }]);
  });

  test("may differ whenever a reference is taken off beside another change, whatever each does alone", () => {
    const off = (id: number, then: Owner | "idle") =>
      moving(id, other, then === "idle" ? null : then, { action: "REMOVE", ...(then === "idle" && { reference: suggestedReference() }) });
    // one team's reference is replaced by another team's: alone, each leaves none
    expect(differing(setting(other, other), off(2, null), moving(3, other, null))).toEqual([{ id: 1, toadie: "MAY" }]);
    // two removals without an effect alone may leave none, or a team that nothing names now
    expect(differing(setting(other, named), off(2, "idle"), off(3, "idle"))).toEqual([{ id: 1, toadie: "MAY" }]);
    expect(differing(setting(other, null), off(2, "idle"), off(3, "idle"))).toEqual([{ id: 1, toadie: "MAY" }]);
    // the row that takes the owner away asks nothing
    expect(differing({ ...setting(other, named), action: "CLEAR", owner: null }, off(2, null), off(3, null))).toEqual([]);
  });

  test("counts no reference that is skipped", () => {
    const gone = moving(2, named, null, { action: "REMOVE" });
    const same = moving(3, null, null, { reference: suggestedReference() });
    expect(differing(setting(other, named), gone, { ...same, condition: "RIVAL" })).toEqual([]);
  });

  test("lists a row once, beside the references it is compared after", () => {
    const rows = [setting(third, named), moving(2, named, other), moving(3, named, null)];
    const risks = ownerRisks(rows);
    expect(risks.differing).toHaveLength(1);
    expect(risks.changing.map((row) => row.id)).toEqual([2, 3]);
  });

  test("leaves the words of a single row about now", () => {
    expect(ownerEffectOf(setting(other, named))).toEqual({ key: "suggestions.owner.toadieDiffers", name: "Payments" });
    expect(ownerEffectOf(setting(other, other))).toBeNull();
  });
});
