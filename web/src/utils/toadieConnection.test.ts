import { describe, expect, test } from "vitest";
import { ApiError } from "../api/http";
import { toadieConnection } from "../test/assetFixtures";
import {
  connectionRequest,
  draftOf,
  isRelationName,
  judgeConnection,
  rebaseConnection,
  refusedField,
  sameToadieServer,
} from "./toadieConnection";

describe("two addresses of one server", () => {
  test.each([
    ["https://toadie.internal", "HTTPS://Toadie.Internal/", true],
    ["https://toadie.internal", "https://toadie.internal:443", true],
    ["http://toadie.internal:80/a/", " http://toadie.internal/a ", true],
    ["https://toadie.internal", "http://toadie.internal", false],
    ["https://toadie.internal", "https://toadie.internal:8443", false],
    ["https://toadie.internal/a", "https://toadie.internal/A", false],
    ["https://toadie.internal", "https://toadie.internal.example.test", false],
    ["toadie", "toadie/", false],
  ])("%s and %s: %s", (one, other, same) => {
    expect(sameToadieServer(one, other)).toBe(same);
  });
});

describe("what the form of the connection judges", () => {
  const stored = toadieConnection();
  const judge = (patch: Partial<ReturnType<typeof draftOf>>, connection = stored) =>
    judgeConnection({ ...draftOf(connection), ...patch }, connection);

  test("a blank key is kept for the same server, and asked for by another", () => {
    expect(judge({ baseUrl: "https://TOADIE.internal/" })).toMatchObject({ keyRequired: false, canRead: true, valid: true });
    expect(judge({ baseUrl: "https://other.internal" })).toMatchObject({ keyRequired: true, addressChanged: true, valid: false });
    expect(judge({ baseUrl: "https://other.internal", apiKey: "k" })).toMatchObject({ canRead: true, valid: true });
  });

  test("reading is not switched on without an address and a key", () => {
    const never = toadieConnection({ baseUrl: null, hasApiKey: false, enabled: false, revision: 0 });
    expect(judge({}, never)).toMatchObject({ reading: false, canRead: false });
    expect(judge({ baseUrl: "https://toadie.internal" }, never).reading).toBe(false);
    expect(judge({ baseUrl: "https://toadie.internal", apiKey: "k" }, never)).toMatchObject({ reading: true, valid: true });
  });

  test("a reading that was on is not switched off by the form on its own", () => {
    expect(judge({ baseUrl: "" })).toMatchObject({ reading: true, readingWithoutAddress: true, valid: false });
    expect(judge({ baseUrl: "", enabled: false })).toMatchObject({ reading: false, valid: true });
    const unreadable = toadieConnection({ apiKeyUnreadable: true });
    expect(judge({}, unreadable)).toMatchObject({ reading: true, keyRequired: true, valid: false });
    expect(judge({ enabled: false }, unreadable)).toMatchObject({ keyRequired: false, valid: true });
  });

  test("a key needs an address", () => {
    expect(judge({ baseUrl: "", enabled: false, apiKey: "k" })).toMatchObject({ keyWithoutAddress: true, valid: false });
  });

  test.each([
    [59, false],
    [60, true],
    [3600, true],
    [3601, false],
    [61.5, false],
    ["", false],
  ])("read every %s seconds: %s", (refreshSeconds, valid) => {
    expect(judge({ refreshSeconds }).secondsValid).toBe(valid);
  });

  test("a save names no key that was not typed, and the revision that was read", () => {
    expect(connectionRequest({ ...draftOf(stored), browserUrl: "  " }, stored)).toEqual({
      baseUrl: "https://toadie.internal",
      browserUrl: null,
      enabled: true,
      refreshSeconds: 300,
      usageRelations: ["uses", "produces_datasets", "consumes_datasets"],
      revision: 4,
    });
  });

  test.each([
    ["uses", true],
    ["Zażółć", true],
    // The two joiners that some scripts and emoji need.
    ["a\u200Cb\u200Dc", true],
    ["a".repeat(100), true],
    ["a".repeat(101), false],
    ["", false],
    ["depends on", false],
    ["uses\t", false],
    ["a\u00A0b", false],
    ["a\u0007b", false],
    ["a\u202Eb", false],
    ["a\u200Bb", false],
    ["a\uFEFFb", false],
    ["a\u{E0041}b", false],
    ["a\uD800", false],
    ["a\u{1F600}", true],
  ])("%j as the name of a relation: %s", (name, taken) => {
    expect(isRelationName(name)).toBe(taken);
  });

  test("relations are held to what the server takes: up to 20 names, each one word", () => {
    const names = (count: number) => Array.from({ length: count }, (_, i) => `r${i}`);
    expect(judge({ usageRelations: [] })).toMatchObject({ relationsProblem: null, valid: true });
    expect(judge({ usageRelations: names(20) })).toMatchObject({ relationsProblem: null, valid: true });
    expect(judge({ usageRelations: names(21) })).toMatchObject({ relationsProblem: "tooMany", valid: false });
    expect(judge({ usageRelations: ["depends on"] })).toMatchObject({ relationsProblem: "name", valid: false });
  });
});

describe("the form on top of a newer connection", () => {
  const loaded = toadieConnection();
  const fresh = toadieConnection({ revision: 5, refreshSeconds: 900, browserUrl: "https://links.example.test", enabled: false });

  test("keeps what was typed and takes the newer value of the rest", () => {
    const typed = { ...draftOf(loaded), refreshSeconds: 120, apiKey: "k" };
    expect(rebaseConnection(typed, loaded, fresh)).toEqual({
      draft: { ...draftOf(fresh), refreshSeconds: 120, apiKey: "k" },
      keyCleared: false,
    });
  });

  test("takes the newer relations unless they were changed here; their order is no change", () => {
    const newer = toadieConnection({ revision: 5, usageRelations: ["uses"] });
    const same = { ...draftOf(loaded), usageRelations: ["consumes_datasets", "uses", "produces_datasets"] };
    expect(rebaseConnection(same, loaded, newer).draft.usageRelations).toEqual(["uses"]);
    const changed = { ...draftOf(loaded), usageRelations: ["reads"] };
    expect(rebaseConnection(changed, loaded, newer).draft.usageRelations).toEqual(["reads"]);
  });

  test("never carries a typed key to another server", () => {
    const moved = toadieConnection({ revision: 5, baseUrl: "https://other.internal" });
    const rebased = rebaseConnection({ ...draftOf(loaded), apiKey: "k" }, loaded, moved);
    expect(rebased.keyCleared).toBe(true);
    expect(rebased.draft).toMatchObject({ baseUrl: "https://other.internal", apiKey: "" });
  });
});

describe("the field a refusal is about", () => {
  test.each([
    ["baseUrl must be an https address", "baseUrl"],
    ["browserUrl must name a host", "browserUrl"],
    ["apiKey is required for a new server address", "apiKeyRequired"],
    ["apiKey must be printable ASCII", "apiKey"],
    ["refreshSeconds must be between 60 and 3600", "refreshSeconds"],
    // Every refusal of the list, as `ToadieConnectionService.kt` words it.
    ["usageRelations must name at most 20 relations", "usageRelations"],
    ["usageRelations: each name must not be empty", "usageRelations"],
    ["usageRelations: each name must be at most 100 characters", "usageRelations"],
    ["usageRelations: each name must not contain a space, a control character or an invisible character", "usageRelations"],
    ["usageRelations: each name must not contain a character that is cut in two", "usageRelations"],
    ["usageRelations must not name a relation twice", "usageRelations"],
    ["Unknown member", null],
  ])("%s", (detail, field) => {
    expect(refusedField(new ApiError(400, { detail }))).toBe(field);
  });

  test("is none for another status", () => {
    expect(refusedField(new ApiError(409, { detail: "baseUrl" }))).toBeNull();
  });
});
