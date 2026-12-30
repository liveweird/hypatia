import type { Suggestion } from "../api/suggestions";
import { ref } from "./assetFixtures";

const DAY = 24 * 60 * 60 * 1000;

/** A waiting suggestion to set the description of `billing.public.customers.email`, ready to approve. */
export function suggestion(overrides: Partial<Suggestion> = {}): Suggestion {
  return {
    id: 1,
    status: "PENDING",
    kind: "DESCRIPTION",
    action: "SET",
    asset: ref(),
    table: ref({ id: 11, kind: "TABLE", name: "customers", path: "billing.public.customers", tableId: null }),
    suggestedPath: "billing.public.customers.email",
    suggestedTargetPath: null,
    text: "The address invoices are sent to.",
    origin: null,
    classification: null,
    owner: null,
    linkKind: null,
    target: null,
    transformation: null,
    linkId: null,
    reference: null,
    current: { text: null, origin: null, owner: null, transformation: null, toadieOwner: null },
    condition: "OK",
    conditionStamp: "stamp-1",
    assetRevision: 4,
    client: { id: 7, name: "profiler", revoked: false },
    keyNarrowed: false,
    createdAt: Date.now() - 3 * DAY,
    earlierRejection: null,
    decidedByName: null,
    decidedAt: null,
    reason: null,
    edited: false,
    ...overrides,
  };
}

/** The reference a suggestion is about: `service / checkout`, which is in Toadie and has no title. */
export function suggestedReference(overrides: Partial<NonNullable<Suggestion["reference"]>> = {}): NonNullable<Suggestion["reference"]> {
  return {
    kind: "SAME",
    blueprint: "service",
    identifier: "checkout",
    referenceId: null,
    title: null,
    toadieState: "CURRENT",
    goneSince: null,
    ownerEffect: null,
    suggestedAs: null,
    ...overrides,
  };
}

/** A waiting suggestion to add (or remove) a reference to Toadie on the table `billing.public.customers`. */
export function referenceSuggestion(overrides: Partial<Suggestion> = {}): Suggestion {
  return suggestion({
    kind: "REFERENCE",
    action: "ADD",
    asset: ref({ id: 11, kind: "TABLE", name: "customers", path: "billing.public.customers", tableId: null }),
    table: null,
    suggestedPath: "billing.public.customers",
    text: null,
    reference: suggestedReference(),
    ...overrides,
  });
}
