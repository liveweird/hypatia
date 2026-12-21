import { describe, expect, test } from "vitest";
import {
  classifiedListLink,
  suggestionsBeneathLink,
  suggestionsOfAssetLink,
  suggestionsOfKeyLink,
  unfilteredDuplicatesLink,
  unfilteredListLink,
  unownedTablesLink,
  waitingSuggestionsLink,
} from "./viewLinks";

// The in-app presets are addresses, so they work in a new tab and write nothing when followed.
describe("the links the application itself offers", () => {
  test("a list without filters says so, so it opens unfiltered for somebody who remembers some", () => {
    expect(unfilteredListLink("/tables")).toBe("/tables?filters=none");
    expect(unfilteredListLink("/columns")).toBe("/columns?filters=none");
    expect(unfilteredDuplicatesLink()).toBe("/duplicates?filters=none");
  });

  test("a classification and the tables nobody owns", () => {
    expect(classifiedListLink("/columns", "gdpr")).toBe("/columns?classification=gdpr");
    expect(classifiedListLink("/tables", "a b&c")).toBe("/tables?classification=a+b%26c");
    expect(unownedTablesLink()).toBe("/tables?unowned=true");
  });

  test("what waits, of an asset, of a key and beneath a database or a schema: ids only", () => {
    expect(waitingSuggestionsLink()).toBe("/suggestions?filters=none");
    expect(suggestionsOfAssetLink({ id: 30 })).toBe("/suggestions?assetId=30");
    expect(suggestionsOfKeyLink({ id: 2 })).toBe("/suggestions?clientId=2");
    expect(suggestionsBeneathLink({ kind: "DATABASE", id: 1, databaseId: 1 })).toBe("/suggestions?databaseId=1");
    expect(suggestionsBeneathLink({ kind: "SCHEMA", id: 5, databaseId: 1 })).toBe("/suggestions?databaseId=1&schemaId=5");
    expect(suggestionsBeneathLink({ kind: "TABLE", id: 10, databaseId: 1 })).toBe("/suggestions?tableId=10");
  });
});
