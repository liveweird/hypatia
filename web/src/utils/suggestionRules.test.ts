import { describe, expect, test } from "vitest";
import { ref } from "../test/assetFixtures";
import { suggestion } from "../test/suggestionFixtures";
import { canEdit, canForce, changeLabelKey, isReady, qualifiedName } from "./suggestionRules";

describe("what a person may do with a suggestion", () => {
  test("only an OK or an already-so suggestion is ready for bulk approval", () => {
    expect(isReady(suggestion({ condition: "OK" }))).toBe(true);
    expect(isReady(suggestion({ condition: "ALREADY_SO" }))).toBe(true);
    for (const condition of ["CHANGED_SINCE", "REJECTED_BEFORE", "RIVAL", "ASSET_REMOVED", "CLASSIFICATION_GONE", "OWNER_GONE", null] as const) {
      expect(isReady(suggestion({ condition }))).toBe(false);
    }
  });

  test("force passes what the contract lets it pass, and never a link to a removed end", () => {
    for (const condition of ["CHANGED_SINCE", "REJECTED_BEFORE", "RIVAL", "ASSET_REMOVED"] as const) {
      expect(canForce(suggestion({ condition }))).toBe(true);
    }
    for (const condition of ["OK", "ALREADY_SO", "CLASSIFICATION_GONE", "OWNER_GONE", null] as const) {
      expect(canForce(suggestion({ condition }))).toBe(false);
    }
    expect(canForce(suggestion({ kind: "LINK", action: "ADD", condition: "ASSET_REMOVED" }))).toBe(false);
    expect(canForce(suggestion({ kind: "LINK", action: "ADD", condition: "RIVAL" }))).toBe(true);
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
