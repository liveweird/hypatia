import { describe, expect, test } from "vitest";
import { database, trustedCertificate } from "../test/databaseFixtures";
import { EXPIRES_SOON_MILLIS, expiryOf, worstExpiry } from "./certificateExpiry";

const NOW = 1_800_000_000_000;
const valid = (notBefore: number, notAfter: number) => ({ notBefore, notAfter });

describe("expiryOf", () => {
  test("is soon only inside the window, and expired outside the dates on either side", () => {
    expect(expiryOf(valid(NOW - 1, NOW + EXPIRES_SOON_MILLIS - 1), NOW)).toBe("soon");
    expect(expiryOf(valid(NOW - 1, NOW + EXPIRES_SOON_MILLIS), NOW)).toBe("valid");
    expect(expiryOf(valid(NOW - 10, NOW - 1), NOW)).toBe("expired");
    expect(expiryOf(valid(NOW + 1, NOW + 10), NOW)).toBe("expired");
  });
});

describe("worstExpiry", () => {
  const connection = (tls: "VERIFIED" | "REQUIRED", ...ends: number[]) => ({
    ...database().connection!,
    tls,
    trustedCertificates: ends.map((end, i) => trustedCertificate(`c${i}`, { notBefore: NOW - 1, notAfter: end })),
  });

  test("one that runs out soon, or has run out with nothing that still vouches, is marked", () => {
    expect(worstExpiry(connection("VERIFIED", NOW + 1), NOW)).toBe("soon");
    expect(worstExpiry(connection("VERIFIED", NOW - 1), NOW)).toBe("expired");
    expect(worstExpiry(connection("VERIFIED", NOW - 1, NOW - 2), NOW)).toBe("expired");
    expect(worstExpiry(connection("VERIFIED", NOW + 1, NOW - 1), NOW)).toBe("soon");
    expect(worstExpiry(connection("VERIFIED", NOW + 10 * EXPIRES_SOON_MILLIS), NOW)).toBeNull();
  });

  test("a certificate that stays in its dates is a rotation, and nothing is marked", () => {
    expect(worstExpiry(connection("VERIFIED", NOW - 1, NOW + 10 * EXPIRES_SOON_MILLIS), NOW)).toBeNull();
    expect(worstExpiry(connection("VERIFIED", NOW + 1, NOW + 10 * EXPIRES_SOON_MILLIS), NOW)).toBeNull();
  });

  test("nothing where there is no connection, or the certificate is not checked", () => {
    expect(worstExpiry(null, NOW)).toBeNull();
    expect(worstExpiry(connection("REQUIRED", NOW + 1), NOW)).toBeNull();
  });
});
