// What the form of the connection to Toadie judges while it is typed, what it sends, and what it makes of a refusal. The server is
// the authority (`ToadieConnectionService.kt`); this says at the field what it would refuse.

import { ApiError } from "../api/http";
import type { ToadieConnection, ToadieConnectionRequest, ToadieConnectionTestRequest } from "../api/toadie";
import { TOADIE_REFRESH_MAX_SECONDS, TOADIE_RELATION_NAME_MAX, TOADIE_USAGE_RELATIONS_MAX } from "./limits";

/** What the form holds while the connection is edited. */
export type ConnectionDraft = {
  baseUrl: string;
  browserUrl: string;
  apiKey: string;
  /** Whether Toadie is to be read; what the switch shows also asks for an address and a key (`judgeConnection`). */
  enabled: boolean;
  refreshSeconds: number | string;
  /** The relations of Toadie that mean use. */
  usageRelations: string[];
};

export function draftOf(stored: ToadieConnection): ConnectionDraft {
  return {
    baseUrl: stored.baseUrl ?? "",
    browserUrl: stored.browserUrl ?? "",
    apiKey: "",
    // A first connection is meant to be read: the switch comes on once there is an address and a key.
    enabled: stored.baseUrl === null || stored.enabled,
    refreshSeconds: stored.refreshSeconds,
    usageRelations: stored.usageRelations,
  };
}

// What the server takes for no name (`toadieName`): a space, a control character, half a character, and the characters it calls
// invisible (`isInvisibleCodePoint`), which leave out the two joiners that some scripts and emoji need.
const NOT_IN_A_NAME = /[\s\p{Cc}\p{Cs}\u00AD\u061C\u180E\u200B\u200E\u200F\u202A-\u202E\u2060-\u2064\u2066-\u2069\uFEFF\uFFF9-\uFFFB\u{E0000}-\u{E007F}]/u;

/** Whether the server takes this as the name of a relation. */
export function isRelationName(name: string): boolean {
  return name !== "" && name.length <= TOADIE_RELATION_NAME_MAX && !NOT_IN_A_NAME.test(name);
}

/** Why the server would refuse these relations, or null. */
function relationsProblemOf(relations: string[]): "tooMany" | "name" | null {
  if (!relations.every(isRelationName)) return "name";
  return relations.length > TOADIE_USAGE_RELATIONS_MAX ? "tooMany" : null;
}

const USUAL_PORTS = new Map([["http", ":80"], ["https", ":443"]]);

/**
 * An address as the server compares two (`toadieNormalisedAddress`): the scheme and host without case, no usual port, no trailing
 * slash. What is no address is compared as typed.
 */
function serverOf(address: string): string {
  const typed = address.trim();
  const at = typed.indexOf("://");
  const scheme = typed.slice(0, Math.max(at, 0)).toLowerCase();
  const usualPort = USUAL_PORTS.get(scheme);
  if (usualPort === undefined) return typed;
  const [host, ...path] = typed.slice(at + "://".length).split("/");
  const authority = host.toLowerCase();
  const named = authority.endsWith(usualPort) ? authority.slice(0, -usualPort.length) : authority;
  while (path.at(-1) === "") path.pop();
  return [`${scheme}://${named}`, ...path].join("/");
}

/** Whether two addresses are of one server: the stored key goes to no other. */
export function sameToadieServer(one: string, other: string): boolean {
  return serverOf(one) === serverOf(other);
}

export function judgeConnection(draft: ConnectionDraft, stored: ToadieConnection) {
  const address = draft.baseUrl.trim();
  const typedKey = draft.apiKey.trim();
  const sameAddress = address !== "" && stored.baseUrl !== null && sameToadieServer(stored.baseUrl, address);
  const storedUsable = sameAddress && stored.hasApiKey && !stored.apiKeyUnreadable;
  const canRead = address !== "" && (typedKey !== "" || storedUsable);
  // The switch is not turned on without an address and a key. One that was on stays on until it is turned off, so that nothing
  // stops being read without the person seeing why the form cannot be saved.
  const reading = draft.enabled && (canRead || stored.enabled);
  const keyRequired = address !== "" && (!sameAddress || (reading && !storedUsable));
  const keyMissing = keyRequired && typedKey === "";
  const keyWithoutAddress = address === "" && typedKey !== "";
  const readingWithoutAddress = reading && address === "";
  const seconds = draft.refreshSeconds;
  const secondsValid =
    typeof seconds === "number" &&
    Number.isInteger(seconds) &&
    seconds >= stored.minRefreshSeconds &&
    seconds <= TOADIE_REFRESH_MAX_SECONDS;
  const relationsProblem = relationsProblemOf(draft.usageRelations);
  return {
    reading,
    canRead,
    /** A stored key would be kept by leaving the field blank. */
    storedUsable,
    addressChanged: address !== "" && stored.baseUrl !== null && !sameAddress,
    keyRequired,
    keyWithoutAddress,
    readingWithoutAddress,
    secondsValid,
    relationsProblem,
    valid: !keyMissing && !keyWithoutAddress && !readingWithoutAddress && secondsValid && relationsProblem === null,
  };
}

export function connectionRequest(draft: ConnectionDraft, stored: ToadieConnection): ToadieConnectionRequest {
  const apiKey = draft.apiKey.trim();
  return {
    baseUrl: draft.baseUrl.trim() || null,
    browserUrl: draft.browserUrl.trim() || null,
    ...(apiKey === "" ? {} : { apiKey }),
    enabled: judgeConnection(draft, stored).reading,
    refreshSeconds: Number(draft.refreshSeconds),
    usageRelations: draft.usageRelations,
    revision: stored.revision,
  };
}

export function connectionTestRequest(draft: ConnectionDraft): ToadieConnectionTestRequest {
  const apiKey = draft.apiKey.trim();
  return { baseUrl: draft.baseUrl.trim(), ...(apiKey === "" ? {} : { apiKey }) };
}

/** Whether two choices name the same relations; the order says nothing. */
const sameNames = (one: string[], other: string[]) => one.length === other.length && one.every((name) => other.includes(name));

/**
 * The draft on top of a newer state of the connection: a field the person changed keeps what they typed, every other takes the newer
 * value. A typed key is kept only while the address is the one it was typed beside: it is never carried to another server.
 */
export function rebaseConnection(
  draft: ConnectionDraft,
  loaded: ToadieConnection,
  fresh: ToadieConnection,
): { draft: ConnectionDraft; keyCleared: boolean } {
  const before = draftOf(loaded);
  const now = draftOf(fresh);
  const pick = <K extends keyof ConnectionDraft>(field: K) => (draft[field] !== before[field] ? draft[field] : now[field]);
  const baseUrl = pick("baseUrl");
  const keyCleared = draft.apiKey !== "" && !sameToadieServer(draft.baseUrl, baseUrl);
  return {
    draft: {
      baseUrl,
      browserUrl: pick("browserUrl"),
      apiKey: keyCleared ? "" : draft.apiKey,
      enabled: pick("enabled"),
      refreshSeconds: pick("refreshSeconds"),
      usageRelations: sameNames(draft.usageRelations, before.usageRelations) ? now.usageRelations : draft.usageRelations,
    },
    keyCleared,
  };
}

/** The field a `400` is about, told by the member its `detail` starts with; nothing else of the server's words is read or shown. */
export type RefusedField = "baseUrl" | "browserUrl" | "apiKey" | "apiKeyRequired" | "refreshSeconds" | "usageRelations";

export function refusedField(error: unknown): RefusedField | null {
  if (!(error instanceof ApiError) || error.status !== 400) return null;
  const detail = error.detail ?? "";
  if (detail.startsWith("apiKey is required")) return "apiKeyRequired";
  return (["baseUrl", "browserUrl", "apiKey", "refreshSeconds", "usageRelations"] as const).find((field) => detail.startsWith(field)) ?? null;
}
