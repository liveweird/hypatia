import type { Database, TrustedCertificate } from "../api/databases";

/**
 * A certificate that runs out within this is marked, so that it can be renewed before an import fails on it. The server writes to
 * whoever scheduled the imports at the same moment (`CERTIFICATE_WARNING_MILLIS` in `CatalogDatabases.kt`).
 */
export const EXPIRES_SOON_MILLIS = 30 * 24 * 60 * 60 * 1000;

export type Expiry = "expired" | "soon" | "valid";

/** Past its dates a certificate vouches for nobody; "soon" is within [EXPIRES_SOON_MILLIS] of its end. */
export function expiryOf(certificate: Pick<TrustedCertificate, "notBefore" | "notAfter">, now: number): Expiry {
  if (certificate.notAfter < now || certificate.notBefore > now) return "expired";
  return certificate.notAfter - now < EXPIRES_SOON_MILLIS ? "soon" : "valid";
}

/**
 * What a connection trusts that has run out or runs out soon: null where nothing is, and also where another certificate is in its
 * dates and stays so (a rotation: the replacement is added and the old one left to lapse, and imports keep working). Otherwise
 * "soon" while one still vouches, "expired" when none does. Only where the certificate is checked, which is the only place the
 * server keeps any.
 */
export function worstExpiry(connection: Database["connection"], now: number): "expired" | "soon" | null {
  if (!connection || connection.tls !== "VERIFIED") return null;
  const found = connection.trustedCertificates.map((certificate) => expiryOf(certificate, now));
  if (found.includes("valid")) return null;
  if (found.includes("soon")) return "soon";
  return found.includes("expired") ? "expired" : null;
}
