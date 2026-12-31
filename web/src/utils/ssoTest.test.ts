import { afterEach, describe, expect, test, vi } from "vitest";
import { forgetSsoTest, lostSsoTestAddress, rememberSsoTest, ssoTestCodeFromHash } from "./ssoTest";

afterEach(() => {
  vi.unstubAllGlobals();
  sessionStorage.clear();
  localStorage.clear();
});

describe("the memory of a test sign-in", () => {
  test("is of the person who started it, until it is forgotten", () => {
    localStorage.setItem("hypatia.auth.userId", "7");
    rememberSsoTest();
    expect(lostSsoTestAddress("#sso_error=failed")).toBe("/settings#sso_test=not_returned");
    forgetSsoTest();
    expect(lostSsoTestAddress("#sso_error=failed")).toBeNull();
  });

  test("is only lost where the browser blocks storage", () => {
    const blocked = () => {
      throw new DOMException("blocked", "SecurityError");
    };
    vi.stubGlobal("sessionStorage", { getItem: blocked, setItem: blocked, removeItem: blocked });
    expect(() => rememberSsoTest()).not.toThrow();
    expect(() => forgetSsoTest()).not.toThrow();
    expect(lostSsoTestAddress("#sso_error=failed")).toBeNull();
  });

  test("a fragment without a code has none, and a code that is not known is a failure", () => {
    expect(ssoTestCodeFromHash("")).toBeNull();
    expect(ssoTestCodeFromHash("#other=1")).toBeNull();
    expect(ssoTestCodeFromHash("#sso_test=ok")).toBe("ok");
    expect(ssoTestCodeFromHash("#sso_test=<script>")).toBe("failed");
  });
});
