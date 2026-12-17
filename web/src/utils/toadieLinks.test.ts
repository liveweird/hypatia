import { describe, expect, test } from "vitest";
import { entityViewPath, parseToadieLink, toadieEntityOfPath, toadieEntityUrl } from "./toadieLinks";

// The cases of Toadie's own entityLinks.test.ts for entityViewPath: the two address forms and their encoding are its public promise.
describe("entityViewPath", () => {
  test("is the readable path for an ordinary identity", () => {
    expect(entityViewPath("service", "payments-api")).toBe("/entities/service/payments-api");
  });
  test("encodes each part, the five characters encodeURIComponent leaves bare included", () => {
    expect(entityViewPath("service", "it's+1")).toBe("/entities/service/it%27s%2B1");
    expect(entityViewPath("service", "a(b)*!")).toBe("/entities/service/a%28b%29%2A%21");
    expect(entityViewPath("service", "zażółć")).toBe("/entities/service/za%C5%BC%C3%B3%C5%82%C4%87");
  });
  test("writes a trailing dot of the identifier as %2E", () => {
    expect(entityViewPath("service", "v1.")).toBe("/entities/service/v1%2E");
    expect(entityViewPath("service", "v1.2")).toBe("/entities/service/v1.2");
  });
  test("falls back to the query form for a slash or backslash", () => {
    expect(entityViewPath("repository", "org/repo")).toBe("/entities/view?blueprint=repository&identifier=org%2Frepo");
    expect(entityViewPath("a/b", "x")).toBe("/entities/view?blueprint=a%2Fb&identifier=x");
    expect(entityViewPath("service", "a\\b")).toBe("/entities/view?blueprint=service&identifier=a%5Cb");
  });
  test("falls back to the query form for the identifier edit, in any case", () => {
    expect(entityViewPath("service", "Edit")).toBe("/entities/view?blueprint=service&identifier=Edit");
    expect(entityViewPath("5", "EDIT")).toBe("/entities/view?blueprint=5&identifier=EDIT");
  });
  test("falls back to the query form for a dot segment", () => {
    expect(entityViewPath("..", "x")).toBe("/entities/view?blueprint=..&identifier=x");
    expect(entityViewPath("service", ".")).toBe("/entities/view?blueprint=service&identifier=%2E");
  });
  test("keeps reserved-looking blueprint names in the path form", () => {
    expect(entityViewPath("new", "x")).toBe("/entities/new/x");
    expect(entityViewPath("view", "x")).toBe("/entities/view/x");
    expect(entityViewPath("bulk-change", "x")).toBe("/entities/bulk-change/x");
  });
});

describe("toadieEntityUrl", () => {
  test("puts the entity's page under the address, a path prefix included", () => {
    expect(toadieEntityUrl("https://toadie.example.test", "resource", "orders-db")).toBe(
      "https://toadie.example.test/entities/resource/orders-db",
    );
    expect(toadieEntityUrl("https://example.test/toadie", "a/b", "x")).toBe(
      "https://example.test/toadie/entities/view?blueprint=a%2Fb&identifier=x",
    );
  });
});

describe("parseToadieLink", () => {
  const base = "https://toadie.example.test";
  const found = (blueprint: string, identifier: string) => ({ ok: true, blueprint, identifier });

  test("reads the readable form", () => {
    expect(parseToadieLink("https://toadie.example.test/entities/resource/orders-db", base)).toEqual(found("resource", "orders-db"));
    expect(parseToadieLink("  https://toadie.example.test/entities/service/za%C5%BC%C3%B3%C5%82%C4%87  ", base)).toEqual(
      found("service", "zażółć"),
    );
  });
  test("reads the query form", () => {
    expect(parseToadieLink("https://toadie.example.test/entities/view?blueprint=repository&identifier=org%2Frepo", base)).toEqual(
      found("repository", "org/repo"),
    );
  });
  test("a blueprint called view is the path form, not the query form", () => {
    expect(parseToadieLink("https://toadie.example.test/entities/view/x", base)).toEqual(found("view", "x"));
  });
  test("ignores a fragment and the other parameters of the page", () => {
    expect(parseToadieLink("https://toadie.example.test/entities/resource/orders-db?tab=graph#top", base)).toEqual(
      found("resource", "orders-db"),
    );
  });
  test("works under a path prefix and with a default port written out", () => {
    expect(parseToadieLink("https://example.test/toadie/entities/resource/a", "https://example.test/toadie")).toEqual(found("resource", "a"));
    expect(parseToadieLink("https://toadie.example.test:443/entities/resource/a", base)).toEqual(found("resource", "a"));
    expect(parseToadieLink("https://example.test/toadie/entities/view?blueprint=a%2Fb&identifier=x", "https://example.test/toadie")).toEqual(
      found("a/b", "x"),
    );
  });
  test("is the inverse of the builder, for the identities the builder treats specially too", () => {
    const identities: Array<[string, string]> = [
      ["service", "payments-api"],
      ["service", "it's+1"],
      ["service", "a(b)*!"],
      ["service", "zażółć"],
      ["service", "v1."],
      ["service", "v1 2"],
      ["repository", "org/repo"],
      ["a/b", "x"],
      ["service", "a\\b"],
      ["service", "Edit"],
      ["..", "x"],
      ["service", "."],
      ["new", "x"],
      ["view", "x"],
      ["service", "100%"],
      ["service", "a?b=c&d#e"],
    ];
    for (const prefix of ["", "/toadie", "/a/b"]) {
      const root = `https://toadie.example.test${prefix}`;
      for (const [blueprint, identifier] of identities) {
        expect(parseToadieLink(toadieEntityUrl(root, blueprint, identifier), root)).toEqual(found(blueprint, identifier));
      }
    }
  });
  test("refuses what is not an address", () => {
    for (const text of ["", "orders-db", "resource/orders-db", "ftp://toadie.example.test/entities/a/b", "javascript:alert(1)"]) {
      expect(parseToadieLink(text, base)).toEqual({ ok: false, problem: "address" });
    }
  });
  test("refuses another site, another port, another scheme and a path outside the prefix", () => {
    for (const text of [
      "https://other.example.test/entities/resource/a",
      "https://toadie.example.test:8443/entities/resource/a",
      "http://toadie.example.test/entities/resource/a",
      "https://toadie.example.test.evil.test/entities/resource/a",
      "https://user@toadie.example.test@evil.test/entities/resource/a",
    ]) {
      expect(parseToadieLink(text, base)).toEqual({ ok: false, problem: "site" });
    }
    expect(parseToadieLink("https://example.test/other/entities/resource/a", "https://example.test/toadie")).toEqual({ ok: false, problem: "site" });
    expect(parseToadieLink("https://example.test/toadiex/entities/resource/a", "https://example.test/toadie")).toEqual({ ok: false, problem: "site" });
  });
  test("refuses an address of Toadie that is not an entity's page", () => {
    for (const text of [
      "https://toadie.example.test",
      "https://toadie.example.test/entities",
      "https://toadie.example.test/entities/resource",
      "https://toadie.example.test/entities/resource/a/b",
      "https://toadie.example.test/entities/view",
      "https://toadie.example.test/entities/view?blueprint=resource",
      "https://toadie.example.test/entities/view?blueprint=&identifier=a",
      "https://toadie.example.test/entities/resource/%E0%A4%A",
      "https://toadie.example.test/entities/view?blueprint=resource&identifier=%E0%A4%A",
      "https://toadie.example.test/entities/view?blueprint=%E0%A4%A&identifier=a",
      "https://toadie.example.test/blueprints/resource/a",
    ]) {
      expect(parseToadieLink(text, base)).toEqual({ ok: false, problem: "entity" });
    }
  });
  test("the editor of Toadie, /entities/<x>/edit in any case, is never an entity; the query form of the identifier edit is", () => {
    for (const text of [
      "https://toadie.example.test/entities/resource/edit",
      "https://toadie.example.test/entities/resource/EDIT",
      "https://toadie.example.test/entities/resource/Edit/",
      "https://toadie.example.test/entities/resource/%65dit",
    ]) {
      expect(parseToadieLink(text, base)).toEqual({ ok: false, problem: "entity" });
    }
    expect(parseToadieLink("https://toadie.example.test/entities/view?blueprint=resource&identifier=edit", base)).toEqual(
      found("resource", "edit"),
    );
    expect(parseToadieLink(`${base}${entityViewPath("resource", "Edit")}`, base)).toEqual(found("resource", "Edit"));
  });
  test("one trailing slash of the path form is the same page, two are not", () => {
    expect(parseToadieLink("https://toadie.example.test/entities/resource/orders-db/", base)).toEqual(found("resource", "orders-db"));
    expect(parseToadieLink("https://example.test/toadie/entities/resource/a/", "https://example.test/toadie/")).toEqual(found("resource", "a"));
    expect(parseToadieLink("https://toadie.example.test/entities/resource/orders-db//", base)).toEqual({ ok: false, problem: "entity" });
  });
  test("the query form reads a plus as a space and the first of a repeated parameter, as Toadie's own page does", () => {
    expect(parseToadieLink("https://toadie.example.test/entities/view?blueprint=a&identifier=b%2Bc+d&identifier=z", base)).toEqual(
      found("a", "b+c d"),
    );
  });
});

describe("toadieEntityOfPath", () => {
  test("reads the two parts of the address once decoded, a slash, a plus and a trailing dot included", () => {
    expect(toadieEntityOfPath("/toadie/resource/orders-db")).toEqual({ blueprint: "resource", identifier: "orders-db" });
    expect(toadieEntityOfPath("/toadie/a%2Fb/team%2Fpayments%2Bx")).toEqual({ blueprint: "a/b", identifier: "team/payments+x" });
    expect(toadieEntityOfPath("/toadie/resource/v1%2E")).toEqual({ blueprint: "resource", identifier: "v1." });
    expect(toadieEntityOfPath("/toadie/resource/v1.")).toEqual({ blueprint: "resource", identifier: "v1." });
    expect(toadieEntityOfPath("/toadie/resource/it%27s%3D%40")).toEqual({ blueprint: "resource", identifier: "it's=@" });
  });
  test("never decodes twice: a literal %2F of an identifier stays what it is", () => {
    expect(toadieEntityOfPath("/toadie/resource/a%252Fb")).toEqual({ blueprint: "resource", identifier: "a%2Fb" });
    expect(toadieEntityOfPath("/toadie/resource/100%25")).toEqual({ blueprint: "resource", identifier: "100%" });
  });
  test("a part that is not valid percent-encoding is kept as it is, one trailing slash is the same page, anything else is not the page", () => {
    expect(toadieEntityOfPath("/toadie/resource/%E0%A4%A")).toEqual({ blueprint: "resource", identifier: "%E0%A4%A" });
    expect(toadieEntityOfPath("/toadie/resource/orders-db/")).toEqual({ blueprint: "resource", identifier: "orders-db" });
    expect(toadieEntityOfPath("/Toadie/resource/a%252Fb")).toEqual({ blueprint: "resource", identifier: "a%2Fb" });
    expect(toadieEntityOfPath("/toadie/resource")).toBeNull();
    expect(toadieEntityOfPath("/toadie/resource/a/b")).toBeNull();
    expect(toadieEntityOfPath("/assets/resource/a")).toBeNull();
  });
  test("is the inverse of the address Toadie writes for an identifier", () => {
    for (const identifier of ["orders-db", "team/payments", "a+b c", "v1.", "it's (1)*!", "zażółć", "100%", "a%2Fb", "\\x"]) {
      const written = `/toadie/resource/${encodeURIComponent(identifier)}`;
      expect(toadieEntityOfPath(written)).toEqual({ blueprint: "resource", identifier });
    }
  });
});
