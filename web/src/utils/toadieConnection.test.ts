import { describe, expect, test } from "vitest";
import { ApiError } from "../api/http";
import { toadieConnection } from "../test/assetFixtures";
import { connectionRequest, draftOf, judgeConnection, rebaseConnection, refusedField, sameToadieServer } from "./toadieConnection";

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
      revision: 4,
    });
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
    ["Unknown member", null],
  ])("%s", (detail, field) => {
    expect(refusedField(new ApiError(400, { detail }))).toBe(field);
  });

  test("is none for another status", () => {
    expect(refusedField(new ApiError(409, { detail: "baseUrl" }))).toBeNull();
  });
});
