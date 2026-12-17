import { describe, expect, test } from "vitest";
import type { TlsMode } from "../api/databases";
import {
  MAX_CERTIFICATES,
  MAX_CERTIFICATE_TEXT,
  certificateBodies,
  certificateTextProblem,
  certificatesToSend,
  trustNeedsPassword,
} from "./certificates";

const pem = (body: string, label = "CERTIFICATE") => `-----BEGIN ${label}-----\n${body}\n-----END ${label}-----\n`;
// 16 characters of base64 each, so that every one of them is a body the server's decoder takes.
const distinct = (count: number) => Array.from({ length: count }, (_, i) => pem(`MIIBcert${String(i).padStart(3, "0")}AAAAA`)).join("");

describe("certificateBodies", () => {
  test("is the base64 of each block without its line breaks, in the order given", () => {
    const text = pem("AAAA\nBBBB\r\nCCCC") + pem("DDDD EEEE");
    expect(certificateBodies(text)).toEqual(["AAAABBBBCCCC", "DDDDEEEE"]);
  });

  test("ignores what stands around the blocks, as the server does (openssl s_client output pastes)", () => {
    const text = `Certificate chain\n 0 s:CN = db.internal\n${pem("AAAA")}---\nServer certificate\n`;
    expect(certificateBodies(text)).toEqual(["AAAA"]);
  });

  test("counts a certificate that is there twice once", () => {
    expect(certificateBodies(pem("AAAA") + pem("BBBB") + pem("AAAA\n"))).toEqual(["AAAA", "BBBB"]);
  });

  test("leaves the padding out, because the server takes a body without it: the same certificate is the same either way", () => {
    expect(certificateBodies(pem("AAAAAAAAAAAAAA=="))).toEqual(["AAAAAAAAAAAAAA"]);
    expect(certificateBodies(pem("AAAAAAAAAAAAAA"))).toEqual(["AAAAAAAAAAAAAA"]);
    expect(certificateBodies(pem("AAAAAAAAAAAAAA==") + pem("AAAAAAAAAAAAAA"))).toEqual(["AAAAAAAAAAAAAA"]);
  });

  test.each([
    ["a path", "/etc/ssl/certs/ca.pem"],
    ["a file URL", "file:///etc/passwd"],
    ["an env: word", "env:SERVER_CERT"],
    ["a classpath: word", "classpath:ca.pem"],
    ["words that only look like it", "BEGIN CERTIFICATE AAAA END CERTIFICATE"],
    ["nothing", ""],
  ])("finds no certificate in %s", (_what, text) => {
    expect(certificateBodies(text)).toEqual([]);
  });
});

describe("certificatesToSend", () => {
  test("is the blocks only, each rebuilt with lines of 64 characters, and nothing of what stood around them", () => {
    const body = "A".repeat(100);
    const text = `Certificate chain\nMaster-Key: SECRETSECRET\n${pem(body)}---\nSSL-Session:\n    Master-Key: ABCDEF\n${pem("BBBB")}`;
    const sent = certificatesToSend(text)!;
    expect(sent).toBe(
      `-----BEGIN CERTIFICATE-----\n${"A".repeat(64)}\n${"A".repeat(36)}\n-----END CERTIFICATE-----\n` +
        "-----BEGIN CERTIFICATE-----\nBBBB\n-----END CERTIFICATE-----",
    );
    expect(sent).not.toMatch(/Master-Key|SECRET|Certificate chain|SSL-Session/);
  });

  test("writes a missing padding, collapses a copy and keeps the order", () => {
    expect(certificatesToSend(pem("AAAAAAAAAAAAAA") + pem("BBBBBBBBBBBBBB") + pem("AAAAAAAAAAAAAA=="))).toBe(
      pem("AAAAAAAAAAAAAA==") + pem("BBBBBBBBBBBBBB==").trimEnd(),
    );
  });

  test("is nothing for blank text, and for text with a problem", () => {
    expect(certificatesToSend("  \n")).toBeNull();
    expect(certificatesToSend(pem("AAAA") + pem("BBBB", "PRIVATE KEY"))).toBeNull();
    expect(certificatesToSend("-----BEGIN CERTIFICATE-----\nAAAA\n")).toBeNull();
  });
});

describe("certificateTextProblem", () => {
  test.each([
    ["PKCS#8", "PRIVATE KEY"],
    ["RSA", "RSA PRIVATE KEY"],
    ["EC", "EC PRIVATE KEY"],
    ["encrypted", "ENCRYPTED PRIVATE KEY"],
  ])("a %s private key is refused, also among certificates and even when it is the only block", (_kind, label) => {
    const key = pem("AAAA", label);
    expect(certificateTextProblem(key)).toBe("privateKey");
    expect(certificateTextProblem(pem("CERT") + key)).toBe("privateKey");
    expect(certificateTextProblem(key + pem("CERT"))).toBe("privateKey");
  });

  test("a hostile text is judged quickly, and every label of a key is still caught", () => {
    const hostile = "-----BEGIN PRIVATE KE".repeat(Math.floor(MAX_CERTIFICATE_TEXT / 21)).padEnd(MAX_CERTIFICATE_TEXT - 8, "-");
    expect(hostile.length).toBeGreaterThanOrEqual(32_760);
    const started = performance.now();
    for (let i = 0; i < 50; i++) expect(certificateTextProblem(hostile)).not.toBe("privateKey");
    expect(certificateTextProblem(hostile + "-----BEGIN PRIVATE KEY-----")).toBe("privateKey");
    // Some milliseconds in all. Reading on to the end of the text from every beginning takes 60 times 50: seconds, on any machine.
    expect(performance.now() - started).toBeLessThan(1_000);
    for (const label of ["PRIVATE KEY", "RSA PRIVATE KEY", "EC PRIVATE KEY", "DSA PRIVATE KEY", "ENCRYPTED PRIVATE KEY", "OPENSSH PRIVATE KEY"]) {
      expect(certificateTextProblem(`-----BEGIN ${label}-----\nAAAA\n-----END ${label}-----`), label).toBe("privateKey");
    }
  });

  test("a private key is refused whatever else is wrong with the text, so the person is told the worst first", () => {
    expect(certificateTextProblem(distinct(MAX_CERTIFICATES + 1) + pem("AAAA", "PRIVATE KEY"))).toBe("privateKey");
  });

  test("blank text is no problem: it means none; text with no block at all is told so", () => {
    expect(certificateTextProblem("")).toBeNull();
    expect(certificateTextProblem("  \n\t ")).toBeNull();
    expect(certificateTextProblem("db.internal.pem")).toBe("none");
    expect(certificateTextProblem("file:///etc/passwd")).toBe("none");
  });

  test.each([
    ["TRUSTED CERTIFICATE", "TRUSTED CERTIFICATE"],
    ["X509 CERTIFICATE", "X509 CERTIFICATE"],
    ["a public key", "PUBLIC KEY"],
    ["a certificate request", "CERTIFICATE REQUEST"],
    ["a label in lower case", "certificate"],
  ])("a block of another kind (%s) is a problem of its own, alone and next to good ones", (_what, label) => {
    expect(certificateTextProblem(pem("AAAA", label))).toBe("notCertificates");
    expect(certificateTextProblem(pem("AAAA") + pem("BBBB", label))).toBe("notCertificates");
    expect(certificateTextProblem(pem("AAAA", label) + pem("BBBB"))).toBe("notCertificates");
  });

  test.each([
    ["a BEGIN without its END", "-----BEGIN CERTIFICATE-----\nAAAA\n"],
    ["a certificate that was cut after the first lines", "-----BEGIN CERTIFICATE-----\nAAAAAAAAAAAAAAAA\nBBBBBBBB"],
    ["an END of another kind", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END TRUSTED CERTIFICATE-----\n"],
    ["a BEGIN line that is cut", "-----BEGIN CERTIFICA"],
  ])("%s says that the certificate is not complete, alone and next to good ones", (_what, cut) => {
    expect(certificateTextProblem(cut)).toBe("incomplete");
    expect(certificateTextProblem(pem("AAAA") + cut)).toBe("incomplete");
    expect(certificateTextProblem(cut + pem("AAAA"))).not.toBeNull();
  });

  test.each([
    ["not base64", "!!!!"],
    ["empty", ""],
    ["a second BEGIN inside the block", "AAAA\n-----BEGIN CERTIFICATE-----\nBBBB"],
    ["one character too many for a length that base64 has", "AAAAA"],
    ["padding where it does not belong", "AA=AAAAA"],
    ["wrong padding", "AAAAA==="],
    ["more than the server takes of one certificate (8 KiB)", "A".repeat(10_924)],
  ])("a body that is %s cannot be read", (_what, body) => {
    expect(certificateTextProblem(pem(body))).toBe("unreadable");
    expect(certificateTextProblem(pem("AAAA") + pem(body))).toBe("unreadable");
  });

  test("the biggest certificate the server takes is not refused here", () => {
    expect(certificateTextProblem(pem("A".repeat(10_920)))).toBeNull();
  });

  test("at most 8 different certificates, and a ninth that cannot be read is read first, as on the server", () => {
    expect(certificateTextProblem(distinct(MAX_CERTIFICATES))).toBeNull();
    expect(certificateTextProblem(distinct(MAX_CERTIFICATES + 1))).toBe("tooMany");
    expect(certificateTextProblem(distinct(MAX_CERTIFICATES) + pem("!!!!"))).toBe("unreadable");
    // The same one nine times is one certificate.
    expect(certificateTextProblem(pem("AAAA").repeat(MAX_CERTIFICATES + 1))).toBeNull();
  });

  test("the limit is on what is sent: certificates that come to more are too long, a long dump around one is not", () => {
    const big = (n: number) => pem(String.fromCharCode(65 + n).repeat(9_000));
    expect(certificateTextProblem(big(0) + big(1) + big(2))).toBeNull();
    expect(certificateTextProblem(big(0) + big(1) + big(2) + big(3))).toBe("tooLong");
    const dump = `${"Certificate chain and a long story\n".repeat(2_000)}${pem("AAAA")}`;
    expect(dump.length).toBeGreaterThan(MAX_CERTIFICATE_TEXT);
    expect(certificateTextProblem(dump)).toBeNull();
  });
});

describe("trustNeedsPassword", () => {
  const verified = { passwordToUnverifiedServer: false };
  const needs = (stored: { passwordToUnverifiedServer: boolean }, was: string[], next: TlsMode, now: string[]) =>
    trustNeedsPassword({ ...stored, bodies: was }, { tls: next, bodies: now });

  test.each([
    ["one is added to one", ["A"], ["A", "B"]],
    ["one replaces another", ["A"], ["B"]],
    ["the last one is removed", ["A"], []],
    ["the first is added to a connection that trusted the installation's own", [], ["A"]],
    ["one is added and one removed in the same save", ["A", "B"], ["A", "C"]],
  ])("asks for the password when %s", (_what, was, now) => {
    expect(needs(verified, was, "VERIFIED", now)).toBe(true);
  });

  test.each([
    ["one of two is removed", ["A", "B"], ["A"]],
    ["two of three are removed", ["A", "B", "C"], ["B"]],
    ["the same ones come in another order", ["A", "B"], ["B", "A"]],
    ["nothing changes", ["A"], ["A"]],
    ["there were none and are none", [], []],
  ])("keeps the password when %s", (_what, was, now) => {
    expect(needs(verified, was, "VERIFIED", now)).toBe(false);
  });

  test("asks when a connection that did not check the certificate comes to check it with one, and not with none", () => {
    expect(needs(verified, [], "VERIFIED", ["A"])).toBe(true);
    expect(needs(verified, [], "VERIFIED", [])).toBe(false);
  });

  test("keeps the password when it could reach any server already (the permission is on) and a certificate comes or goes", () => {
    const permitted = { passwordToUnverifiedServer: true };
    expect(needs(permitted, [], "VERIFIED", ["A", "B"])).toBe(false);
    expect(needs(permitted, ["A"], "VERIFIED", ["B"])).toBe(false);
    expect(needs(permitted, ["A"], "VERIFIED", [])).toBe(false);
  });

  test("asks for nothing where the certificate is not checked: what is pasted there is not kept", () => {
    expect(needs(verified, ["A"], "REQUIRED", [])).toBe(false);
    expect(needs(verified, ["A"], "DISABLED", [])).toBe(false);
    expect(needs(verified, [], "REQUIRED", ["A"])).toBe(false);
  });
});
