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
    current: { text: null, origin: null, owner: null, transformation: null },
    condition: "OK",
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
