import { describe, expect, test } from "vitest";
import { CHANGED_FIELD_KEYS, changeDetails } from "./databaseVocabulary";

describe("changeDetails", () => {
  test("a rename pairs name.from and name.to", () => {
    expect(changeDetails({ "name.from": "orders", "name.to": "sales_orders" })).toEqual([
      { type: "change", field: "name", from: "orders", to: "sales_orders" },
    ]);
  });

  test("a change lists its fields in order, with values, key lists, or just the name", () => {
    expect(
      changeDetails({
        changed: "dataType,keys,comment",
        "dataType.from": "integer",
        "dataType.to": "bigint",
        "keys.added": "orders_pkey, orders_uq",
        "keys.removed": "",
      }),
    ).toEqual([
      { type: "change", field: "dataType", from: "integer", to: "bigint" },
      { type: "list", field: "keys", added: ["orders_pkey", "orders_uq"], removed: [] },
      { type: "named", field: "comment" },
    ]);
  });

  test("foreign keys and view sources are lists with their own labels, and a move between schemas is a rename of schema.table", () => {
    expect(
      changeDetails({
        changed: "references,derivedFrom",
        "references.added": "orders_customer_fk",
        "references.removed": "",
        "derivedFrom.added": "public.orders",
        "derivedFrom.removed": "public.old_orders",
      }),
    ).toEqual([
      { type: "list", field: "references", added: ["orders_customer_fk"], removed: [] },
      { type: "list", field: "derivedFrom", added: ["public.orders"], removed: ["public.old_orders"] },
    ]);
    expect(CHANGED_FIELD_KEYS.references).toBe("databases.field.references");
    expect(CHANGED_FIELD_KEYS.derivedFrom).toBe("databases.field.derivedFrom");
    expect(changeDetails({ "name.from": "public.bills", "name.to": "archive.invoices" })).toEqual([
      { type: "change", field: "name", from: "public.bills", to: "archive.invoices" },
    ]);
  });

  test("no details gives no entries", () => {
    expect(changeDetails({})).toEqual([]);
  });
});
