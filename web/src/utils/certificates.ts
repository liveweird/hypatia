// What the connection form knows about the certificates an administrator pastes. The server reads them for real (and is the one that
// decides); this is only enough to refuse what can never be accepted before anything is sent, and to tell when the stored password
// has to be entered again. Mirrors `connectors/CertificateText.kt` and `DatabaseService.trustChanged`.

import type { TlsMode } from "../api/databases";

/** The most certificates a connection may trust, and the most characters of pasted text. The server's limits. */
export const MAX_CERTIFICATES = 8;
export const MAX_CERTIFICATE_TEXT = 32_768;

export type CertificateTextProblem = "privateKey" | "tooLong" | "none" | "notCertificates" | "incomplete" | "unreadable" | "tooMany";

const BEGIN = "-----BEGIN ";
const DASHES = "-----";
const LABEL = "CERTIFICATE";
const END = "-----END CERTIFICATE-----";
const PEM_LINE = 64;
// The most the server takes of one certificate, in DER bytes.
const MAX_CERTIFICATE_BYTES = 8 * 1024;
// The label alone decides, as on the server: before anything is read, a key block is a key. No dash in the label, so that a hostile
// text of repeated "-----BEGIN " cannot make the match quadratic.
const PRIVATE_KEY_BLOCK = /-----BEGIN [^\r\n-]*PRIVATE KEY/;
// What Java's strict decoder takes: base64, with its padding or without it.
const BASE64_BODY = /^([A-Za-z0-9+/]*)(={0,2})$/;

interface Scan {
  problem: CertificateTextProblem | null;
  /** The base64 of each certificate block found, without white space and padded, each once, in the order given. */
  bodies: string[];
}

/** The body, padded, where the server's decoder would take it and it is not too big for a certificate; null where not. */
function readableBody(body: string): string | null {
  const match = BASE64_BODY.exec(body);
  if (match === null) return null;
  const [, bare, padding] = match;
  const missing = (4 - (bare.length % 4)) % 4;
  if (bare.length === 0 || bare.length % 4 === 1) return null;
  if (padding.length > 0 && padding.length !== missing) return null;
  return Math.floor((bare.length * 3) / 4) > MAX_CERTIFICATE_BYTES ? null : bare + "=".repeat(missing);
}

/**
 * Reads [text] as `CertificateText.readCertificates` does, as far as a page can (it cannot parse a certificate): the first thing wrong
 * stops it, in the server's order, and a body that is no base64 is as unreadable as a certificate that does not parse.
 */
function scan(text: string): Scan {
  const bodies = new Map<string, string>();
  const found = (problem: CertificateTextProblem | null): Scan => ({ problem, bodies: [...bodies.values()] });
  if (PRIVATE_KEY_BLOCK.test(text)) return found("privateKey");
  if (text.trim() === "") return found(null);
  let from = 0;
  for (;;) {
    const begin = text.indexOf(BEGIN, from);
    if (begin < 0) break;
    const labelStart = begin + BEGIN.length;
    const labelEnd = text.indexOf(DASHES, labelStart);
    if (labelEnd < 0) return found("incomplete");
    if (text.slice(labelStart, labelEnd) !== LABEL) return found("notCertificates");
    const bodyStart = labelEnd + DASHES.length;
    const end = text.indexOf(END, bodyStart);
    if (end < 0) return found("incomplete");
    const body = readableBody(text.slice(bodyStart, end).replace(/\s+/g, ""));
    if (body === null) return found("unreadable");
    bodies.set(unpadded(body), body);
    if (bodies.size > MAX_CERTIFICATES) return found("tooMany");
    from = end + END.length;
  }
  return found(bodies.size === 0 ? "none" : null);
}

/** The body without its padding: at most two `=`. */
function unpadded(body: string): string {
  return body.endsWith("==") ? body.slice(0, -2) : body.endsWith("=") ? body.slice(0, -1) : body;
}

function rebuilt(bodies: string[]): string {
  const lines = new RegExp(`.{1,${PEM_LINE}}`, "g");
  return bodies.map((body) => `${BEGIN}${LABEL}${DASHES}\n${body.match(lines)!.join("\n")}\n${END}`).join("\n");
}

/**
 * The base64 of each certificate block in [text] without its white space and without its padding (the server takes a body without
 * it, so with or without it is the same certificate), each once, in the order given. Anything around the blocks is ignored.
 */
export function certificateBodies(text: string): string[] {
  return scan(text).bodies.map(unpadded);
}

/**
 * What is sent: the certificate blocks and nothing else, rebuilt with lines of 64 characters, the same set the same text. What stood
 * around them (an `openssl s_client` dump holds a Master-Key) stays on the page. Null where there is none or where something is wrong.
 */
export function certificatesToSend(text: string): string | null {
  const { problem, bodies } = scan(text);
  return problem === null && bodies.length > 0 ? rebuilt(bodies) : null;
}

/**
 * What is wrong with [text] before it is sent, the worst first and in the server's order; null where nothing is. Blank text is no
 * problem: it means none. A private key is the worst: it must never leave the page, and it is no use to anybody. The limit of
 * characters is on what is sent ([certificatesToSend]), not on what was pasted.
 */
export function certificateTextProblem(text: string): CertificateTextProblem | null {
  const { problem, bodies } = scan(text);
  if (problem !== null) return problem;
  return bodies.length > 0 && rebuilt(bodies).length > MAX_CERTIFICATE_TEXT ? "tooLong" : null;
}

/** The certificates as [certificateBodies] gives them: none where they are not kept (the server stores none unless `tls` is `VERIFIED`). */
type Bodies = ReadonlyArray<string>;

/**
 * Whether saving [next] over [stored] needs the password again, because the stored one would reach a server it could not reach
 * before: a certificate is added or replaced, or the last one is taken away so that the installation's own authorities vouch
 * instead. One of several taken away narrows the trust, and the same ones in another order are the same trust. Nothing is gained
 * where the stored connection could send the password to any server already (its permission is on), and nothing where the
 * certificate is not checked: what is pasted there is not kept.
 */
export function trustNeedsPassword(stored: { passwordToUnverifiedServer: boolean; bodies: Bodies }, next: { tls: TlsMode; bodies: Bodies }): boolean {
  if (next.tls !== "VERIFIED" || stored.passwordToUnverifiedServer) return false;
  const was = new Set(stored.bodies);
  return next.bodies.some((body) => !was.has(body)) || (next.bodies.length === 0 && was.size > 0);
}
