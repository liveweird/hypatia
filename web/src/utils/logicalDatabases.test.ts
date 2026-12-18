import { describe, expect, test } from "vitest";
import { logicalDatabasesProblem } from "./logicalDatabases";

describe("logicalDatabasesProblem", () => {
  test("a Redis takes db and a number of up to five digits, or none at all", () => {
    expect(logicalDatabasesProblem("REDIS", [])).toBeNull();
    expect(logicalDatabasesProblem("REDIS", ["db0", "db15", "db99999"])).toBeNull();
  });

  test.each(["0", "DB1", "db", "db123456", "db1 ", "public"])("%s is not one", (name) => {
    expect(logicalDatabasesProblem("REDIS", ["db0", name])).toBe("databases.form.logicalDatabasesInvalid");
  });

  test("another engine names its schemas as it likes", () => {
    expect(logicalDatabasesProblem("POSTGRESQL", ["public", "sales"])).toBeNull();
  });
});
