import { describe, expect, test } from "vitest";
import {
  classifiedListLink,
  checkPictureLink,
  lineagePictureLink,
  openOwnerQuestionsLink,
  resultsToCheckLink,
  pathsFromLink,
  suggestionsBeneathLink,
  suggestionsOfAssetLink,
  suggestedLinksLink,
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

  test("the owners that wait for a decision, whatever is remembered for the list", () => {
    expect(openOwnerQuestionsLink()).toBe("/owner-questions?filters=none");
  });

  test("the suggestions behind a line of the graph: its two ends, its kind and add or remove, as ids and words only", () => {
    expect(suggestedLinksLink({ sourceId: 10, targetId: 11, kind: "REFERENCES", action: "ADD" })).toBe(
      "/suggestions?linkFromId=10&linkToId=11&linkKind=REFERENCES&linkAction=ADD",
    );
    expect(suggestedLinksLink({ sourceId: 3, targetId: 4, kind: "DUPLICATES", action: "REMOVE" })).toBe(
      "/suggestions?linkFromId=3&linkToId=4&linkKind=DUPLICATES&linkAction=REMOVE",
    );
  });

  test("the list of paths from a table, or from a column at the level of columns", () => {
    expect(pathsFromLink({ id: 3, kind: "TABLE" })).toBe("/lineage?view=paths&fromId=3&filters=none");
    expect(pathsFromLink({ id: 33, kind: "COLUMN" })).toBe("/lineage?view=paths&level=COLUMN&fromId=33&filters=none");
  });

  test("the results to check of one classification, and the picture around one of them with both numbers of steps", () => {
    expect(resultsToCheckLink("gdpr")).toBe("/results-to-check?classification=gdpr");
    expect(checkPictureLink(3, "gdpr")).toBe(
      "/lineage?focusId=3&upstream=3&downstream=3&colorBy=classification&colorClassification=gdpr&filters=none",
    );
  });

  test("the picture around one end of a path says both numbers of steps, at three too, and nothing of the colouring", () => {
    const table = (id: number) => ({ table: { id }, column: null });
    const path = [table(1), table(2), table(3), table(4)];
    expect(lineagePictureLink(path, false)).toBe("/lineage?focusId=1&upstream=0&downstream=3&filters=none");
    expect(lineagePictureLink(path, true)).toBe("/lineage?focusId=4&upstream=3&downstream=0&filters=none");
    const columns = [{ table: { id: 1 }, column: { id: 11 } }, { table: { id: 3 }, column: { id: 31 } }];
    expect(lineagePictureLink(columns, false)).toBe("/lineage?focusId=1&columnId=11&upstream=0&downstream=1&filters=none");
    expect(lineagePictureLink(columns, true)).toBe("/lineage?focusId=3&columnId=31&upstream=1&downstream=0&filters=none");
  });
});
