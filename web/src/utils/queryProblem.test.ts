import { describe, expect, test } from "vitest";
import { ApiError } from "../api/http";
import { queryProblemDiagnostics } from "./queryProblem";

describe("queryProblemDiagnostics", () => {
  test("reads the diagnostics of a refused query", () => {
    const diagnostics = [{ code: "UNKNOWN_LABEL", message: "unknown label", line: 1, column: 5 }];
    expect(queryProblemDiagnostics(new ApiError(400, { title: "Bad", status: 400, diagnostics }))).toEqual(diagnostics);
  });

  test("a 400 without diagnostics, another status and a non-API error carry none", () => {
    expect(queryProblemDiagnostics(new ApiError(400, { title: "Bad", status: 400 }))).toEqual([]);
    expect(queryProblemDiagnostics(new ApiError(500, { diagnostics: [{ message: "x" }] }))).toEqual([]);
    expect(queryProblemDiagnostics(new Error("boom"))).toEqual([]);
    expect(queryProblemDiagnostics(null)).toEqual([]);
  });

  test("drops entries without a message", () => {
    expect(queryProblemDiagnostics(new ApiError(400, { diagnostics: [{ code: "X" }, { message: "ok" }, null] }))).toEqual([
      { message: "ok" },
    ]);
  });
});
