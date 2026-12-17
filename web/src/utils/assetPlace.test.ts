import { describe, expect, test } from "vitest";
import { refPlace } from "./assetPlace";

describe("refPlace", () => {
  test("is the path without the asset's own name, in the form of the lists", () => {
    expect(refPlace({ name: "email", path: "billing.public.customers.email" })).toBe("billing / public / customers");
    expect(refPlace({ name: "public", path: "billing.public" })).toBe("billing");
  });

  test("a database sits nowhere", () => {
    expect(refPlace({ name: "billing", path: "billing" })).toBe("");
  });

  test("a quoted name is cut off, and a quoted path is shown whole", () => {
    expect(refPlace({ name: "a.b", path: 'billing.public."a.b"' })).toBe("billing / public");
    expect(refPlace({ name: "x", path: 'my."db.1".public.x' })).toBe('my."db.1".public');
  });

  test("a path that does not end in the name is shown as it is", () => {
    expect(refPlace({ name: "renamed", path: "billing.public.old" })).toBe("billing.public.old");
  });
});
