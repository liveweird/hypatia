import type { ParseKeys } from "i18next";
import type { DatabaseEngine } from "../api/databases";

/** The names the server accepts for the logical databases of a Redis: `db` and a number of up to five digits (`db0`, `db15`). */
const LOGICAL_DATABASE = /^db\d{1,5}$/;

/** What is wrong with the schemas typed for [engine], as a message key: only a Redis names them so, and the server refuses another word. */
export function logicalDatabasesProblem(engine: DatabaseEngine, schemas: ReadonlyArray<string>): ParseKeys | null {
  return engine === "REDIS" && !schemas.every((name) => LOGICAL_DATABASE.test(name)) ? "databases.form.logicalDatabasesInvalid" : null;
}
