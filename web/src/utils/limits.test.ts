import { describe, expect, test } from "vitest";
import { parse } from "yaml";
import contractSource from "../../../server/src/main/resources/openapi/documentation.yaml?raw";
import { MAX_QUERY_LENGTH } from "../api/queries";
import { DECISION_LIMIT, REASON_MAX } from "../api/suggestions";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import { PAGE_SIZE_OPTIONS } from "../hooks/usePagedSort";
import {
  ASSET_CLASSIFICATIONS_MAX,
  ASSET_LINEAGE_CHECKS_MAX,
  ASSET_DESCRIPTION_MAX,
  BULK_ASSET_LIMIT,
  CLASSIFICATION_DESCRIPTION_MAX,
  CLASSIFICATION_KEY_MAX,
  CLASSIFICATION_NAME_MAX,
  CLASSIFICATION_POSITION_MAX,
  FILTER_LIST_MAX_ITEMS,
  GRAPH_COORDINATE_MAX,
  GRAPH_POSITIONS_FORGET_MAX,
  GRAPH_POSITIONS_KEPT_MAX,
  GRAPH_POSITIONS_PER_SAVE,
  CONNECTION_FIELD_MAX,
  CONNECTION_PASSWORD_MAX,
  DATABASE_NAME_MAX,
  EXEMPTION_NOTE_MAX,
  SCAN_MAX_KEYS,
  SCAN_MAX_SECONDS,
  INTEGRATION_CLIENT_NAME_MAX,
  KEY_DATABASES_MAX,
  LINEAGE_MAX_DEPTH,
  LINEAGE_MAX_OPENED,
  LINEAGE_MAX_PATHS,
  LINK_NOTE_MAX,
  MAIL_FROM_MAX,
  MAIL_HOST_MAX,
  MAIL_PASSWORD_MAX,
  MAIL_PORT_MAX,
  MAIL_PUBLIC_URL_MAX,
  MAIL_USERNAME_MAX,
  ORIGIN_NOTE_MAX,
  OWNER_CONTACT_MAX,
  OWNER_DESCRIPTION_MAX,
  OWNER_KEY_MAX,
  OWNER_NAME_MAX,
  SAVED_FILTER_NAME_MAX,
  SAVED_QUERY_NAME_MAX,
  SSO_CLIENT_ID_MAX,
  SSO_CLIENT_SECRET_MAX,
  SSO_EMAIL_DOMAIN_MAX,
  SSO_EMAIL_DOMAINS_MAX,
  SSO_ISSUER_MAX,
  SSO_LABEL_MAX,
  SSO_SCOPES_MAX,
  TOADIE_ADDRESS_MAX,
  TOADIE_API_KEY_MAX,
  TOADIE_BLUEPRINT_MAX,
  TOADIE_IDENTIFIER_MAX,
  TOADIE_NOTE_MAX,
  TOADIE_REFRESH_MAX_SECONDS,
  TOADIE_RELATION_NAME_MAX,
  TOADIE_SEARCH_MAX,
  TOADIE_USAGE_RELATIONS_MAX,
} from "./limits";
import { MAX_EMAIL_LENGTH, MAX_PASSWORD_BYTES, MAX_USER_NAME_LENGTH } from "./userForm";

// The contract is the authority on every limit; the web types the ones it checks while a person types by hand. This reads the
// contract as test data and fails when a number on either side moves without the other. Nothing is generated: a limit the web does
// not check is not listed, and a limit the web copies is listed with every place of the contract that states it.
const contract = parse(contractSource) as unknown;

/** A dotted path into the contract; a segment `name=x` picks the element of a list whose `name` is `x` (the parameters of an operation). */
function at(path: string): unknown {
  return path.split(".").reduce<unknown>((node, key) => {
    if (!node || typeof node !== "object") return undefined;
    const named = /^name=(.+)$/.exec(key);
    if (named) return Array.isArray(node) ? node.find((item: { name?: string }) => item.name === named[1]) : undefined;
    return (node as Record<string, unknown>)[key];
  }, contract);
}
const field = (schema: string, name: string, limit: "maxLength" | "maxItems" | "maximum" = "maxLength") =>
  `components.schemas.${schema}.properties.${name}.${limit}`;
const parameter = (name: string) => `components.parameters.${name}.schema.maxLength`;

const LIMITS: ReadonlyArray<readonly [name: string, web: number, contractPaths: readonly string[]]> = [
  [
    "FILTER_TEXT_MAX_LENGTH",
    FILTER_TEXT_MAX_LENGTH,
    [parameter("NameSearch"), parameter("AssetSearch"), parameter("SuggestionSearch"), "paths./api/v1/assets.get.parameters.name=dataType.schema.maxLength"],
  ],
  [
    "MAX_QUERY_LENGTH",
    MAX_QUERY_LENGTH,
    [parameter("CatalogQuery"), field("QueryRequest", "query"), field("QueryCheckRequest", "query"), field("SavedQueryRequest", "query")],
  ],
  ["DECISION_LIMIT", DECISION_LIMIT, [field("SuggestionApproveRequest", "ids", "maxItems"), field("SuggestionRejectRequest", "ids", "maxItems")]],
  ["REASON_MAX", REASON_MAX, [field("SuggestionRejectRequest", "reason")]],
  ["MAX_USER_NAME_LENGTH", MAX_USER_NAME_LENGTH, [field("UserCreateRequest", "name"), field("UserUpdateRequest", "name")]],
  [
    "MAX_EMAIL_LENGTH",
    MAX_EMAIL_LENGTH,
    [field("UserCreateRequest", "email"), field("UserUpdateRequest", "email"), field("LoginRequest", "email"), field("PasswordResetRequest", "email")],
  ],
  ["MAX_PASSWORD_BYTES", MAX_PASSWORD_BYTES, [field("PasswordResetConfirmRequest", "password")]],
  ["ASSET_DESCRIPTION_MAX", ASSET_DESCRIPTION_MAX, [field("AssetMetadataRequest", "description"), field("SuggestionApproveOneRequest", "text")]],
  [
    "ASSET_CLASSIFICATIONS_MAX",
    ASSET_CLASSIFICATIONS_MAX,
    [field("AssetMetadataRequest", "classificationIds", "maxItems"), field("AssetBulkMetadataRequest", "addClassificationIds", "maxItems")],
  ],
  ["EXEMPTION_NOTE_MAX", EXEMPTION_NOTE_MAX, [field("LineageExemptionRequest", "note")]],
  ["ORIGIN_NOTE_MAX", ORIGIN_NOTE_MAX, [field("AssetMetadataRequest", "originNote")]],
  ["LINK_NOTE_MAX", LINK_NOTE_MAX, [field("LinkRequest", "note"), field("LinkUpdateRequest", "note")]],
  ["TOADIE_BLUEPRINT_MAX", TOADIE_BLUEPRINT_MAX, [field("ToadieReferenceRequest", "blueprint")]],
  ["TOADIE_IDENTIFIER_MAX", TOADIE_IDENTIFIER_MAX, [field("ToadieReferenceRequest", "identifier")]],
  ["TOADIE_NOTE_MAX", TOADIE_NOTE_MAX, [field("ToadieReferenceRequest", "note")]],
  ["TOADIE_SEARCH_MAX", TOADIE_SEARCH_MAX, [parameter("ToadieEntitySearchText")]],
  [
    "TOADIE_ADDRESS_MAX",
    TOADIE_ADDRESS_MAX,
    [field("ToadieConnectionRequest", "baseUrl"), field("ToadieConnectionRequest", "browserUrl"), field("ToadieConnectionTestRequest", "baseUrl")],
  ],
  ["TOADIE_API_KEY_MAX", TOADIE_API_KEY_MAX, [field("ToadieConnectionRequest", "apiKey"), field("ToadieConnectionTestRequest", "apiKey")]],
  ["TOADIE_REFRESH_MAX_SECONDS", TOADIE_REFRESH_MAX_SECONDS, [field("ToadieConnectionRequest", "refreshSeconds", "maximum")]],
  ["TOADIE_USAGE_RELATIONS_MAX", TOADIE_USAGE_RELATIONS_MAX, ["components.schemas.ToadieUsageRelations.maxItems"]],
  ["TOADIE_RELATION_NAME_MAX", TOADIE_RELATION_NAME_MAX, ["components.schemas.ToadieUsageRelations.items.maxLength"]],
  ["MAIL_HOST_MAX", MAIL_HOST_MAX, [field("MailSettingsRequest", "host"), field("MailSettingsTestRequest", "host")]],
  ["MAIL_PORT_MAX", MAIL_PORT_MAX, [field("MailSettingsRequest", "port", "maximum"), field("MailSettingsTestRequest", "port", "maximum")]],
  ["MAIL_USERNAME_MAX", MAIL_USERNAME_MAX, [field("MailSettingsRequest", "username"), field("MailSettingsTestRequest", "username")]],
  ["MAIL_PASSWORD_MAX", MAIL_PASSWORD_MAX, [field("MailSettingsRequest", "password"), field("MailSettingsTestRequest", "password")]],
  ["MAIL_FROM_MAX", MAIL_FROM_MAX, [field("MailSettingsRequest", "from"), field("MailSettingsTestRequest", "from")]],
  ["MAIL_PUBLIC_URL_MAX", MAIL_PUBLIC_URL_MAX, [field("MailSettingsRequest", "publicUrl")]],
  ["SSO_LABEL_MAX", SSO_LABEL_MAX, [field("SsoSettingsRequest", "label")]],
  ["SSO_ISSUER_MAX", SSO_ISSUER_MAX, [field("SsoSettingsRequest", "issuer")]],
  ["SSO_CLIENT_ID_MAX", SSO_CLIENT_ID_MAX, [field("SsoSettingsRequest", "clientId")]],
  ["SSO_CLIENT_SECRET_MAX", SSO_CLIENT_SECRET_MAX, [field("SsoSettingsRequest", "clientSecret")]],
  ["SSO_SCOPES_MAX", SSO_SCOPES_MAX, [field("SsoSettingsRequest", "scopes")]],
  ["SSO_EMAIL_DOMAINS_MAX", SSO_EMAIL_DOMAINS_MAX, [field("SsoSettingsRequest", "allowedEmailDomains", "maxItems")]],
  ["SSO_EMAIL_DOMAIN_MAX", SSO_EMAIL_DOMAIN_MAX, ["components.schemas.SsoSettingsRequest.properties.allowedEmailDomains.items.maxLength"]],
  ["SAVED_QUERY_NAME_MAX", SAVED_QUERY_NAME_MAX, [field("SavedQueryRequest", "name")]],
  ["SAVED_FILTER_NAME_MAX", SAVED_FILTER_NAME_MAX, [field("SavedFilterRequest", "name")]],
  ["CLASSIFICATION_KEY_MAX", CLASSIFICATION_KEY_MAX, [field("ClassificationRequest", "key"), "components.parameters.ClassificationFilter.schema.items.maxLength"]],
  ["FILTER_LIST_MAX_ITEMS", FILTER_LIST_MAX_ITEMS, ["components.parameters.ClassificationFilter.schema.maxItems", "components.parameters.OwnerFilter.schema.maxItems"]],
  ["CLASSIFICATION_NAME_MAX", CLASSIFICATION_NAME_MAX, [field("ClassificationRequest", "name")]],
  ["CLASSIFICATION_DESCRIPTION_MAX", CLASSIFICATION_DESCRIPTION_MAX, [field("ClassificationRequest", "description")]],
  ["CLASSIFICATION_POSITION_MAX", CLASSIFICATION_POSITION_MAX, [field("ClassificationRequest", "position", "maximum")]],
  ["OWNER_KEY_MAX", OWNER_KEY_MAX, [field("OwnerRequest", "key")]],
  ["OWNER_NAME_MAX", OWNER_NAME_MAX, [field("OwnerRequest", "name")]],
  ["OWNER_CONTACT_MAX", OWNER_CONTACT_MAX, [field("OwnerRequest", "contact")]],
  ["OWNER_DESCRIPTION_MAX", OWNER_DESCRIPTION_MAX, [field("OwnerRequest", "description")]],
  ["GRAPH_POSITIONS_PER_SAVE", GRAPH_POSITIONS_PER_SAVE, [field("GraphPositionsRequest", "positions", "maxItems")]],
  ["GRAPH_COORDINATE_MAX", GRAPH_COORDINATE_MAX, [field("GraphPosition", "x", "maximum"), field("GraphPosition", "y", "maximum")]],
  ["GRAPH_POSITIONS_FORGET_MAX", GRAPH_POSITIONS_FORGET_MAX, ["paths./api/v1/graph/positions.delete.parameters.name=databaseId.schema.maxItems"]],
  ["BULK_ASSET_LIMIT", BULK_ASSET_LIMIT, [field("AssetBulkMetadataRequest", "assetIds", "maxItems")]],
  ["DATABASE_NAME_MAX", DATABASE_NAME_MAX, [field("DatabaseRequest", "name")]],
  [
    "CONNECTION_FIELD_MAX",
    CONNECTION_FIELD_MAX,
    [field("DatabaseConnectionRequest", "host"), field("DatabaseConnectionRequest", "databaseName"), field("DatabaseConnectionRequest", "username")],
  ],
  ["CONNECTION_PASSWORD_MAX", CONNECTION_PASSWORD_MAX, [field("DatabaseConnectionRequest", "password")]],
  ["SCAN_MAX_KEYS", SCAN_MAX_KEYS, [field("DatabaseConnectionRequest", "scanMaxKeys", "maximum")]],
  ["SCAN_MAX_SECONDS", SCAN_MAX_SECONDS, [field("DatabaseConnectionRequest", "scanMaxSeconds", "maximum")]],
  ["INTEGRATION_CLIENT_NAME_MAX", INTEGRATION_CLIENT_NAME_MAX, [field("IntegrationClientRequest", "name")]],
  [
    "KEY_DATABASES_MAX",
    KEY_DATABASES_MAX,
    ["IntegrationClientRequest", "IntegrationClientAccessRequest"].flatMap((schema) => [
      field(schema, "seesDatabaseIds", "maxItems"),
      field(schema, "changesDatabaseIds", "maxItems"),
    ]),
  ],
  [
    "LINEAGE_MAX_DEPTH",
    LINEAGE_MAX_DEPTH,
    ["paths./api/v1/lineage.get.parameters.name=upstream.schema.maximum", "paths./api/v1/lineage.get.parameters.name=downstream.schema.maximum"],
  ],
  [
    "LINEAGE_MAX_OPENED",
    LINEAGE_MAX_OPENED,
    ["paths./api/v1/lineage.get.parameters.name=upstreamOfId.schema.maxItems", "paths./api/v1/lineage.get.parameters.name=downstreamOfId.schema.maxItems"],
  ],
  ["LINEAGE_MAX_PATHS", LINEAGE_MAX_PATHS, [field("LineagePathsResponse", "paths", "maxItems")]],
  ["ASSET_LINEAGE_CHECKS_MAX", ASSET_LINEAGE_CHECKS_MAX, [field("AssetLineageChecks", "items", "maxItems")]],
  // A path of the most steps has one node more than it has steps.
  ["LINEAGE_MAX_DEPTH + 1", LINEAGE_MAX_DEPTH + 1, [field("LineagePath", "nodeIds", "maxItems")]],
];

describe("the limits the web checks by hand", () => {
  test.each(LIMITS)("%s is the contract's", (_name, web, paths) => {
    for (const path of paths) {
      expect(typeof at(path), `the contract has no number at ${path}: was it renamed?`).toBe("number");
      expect(web, `${path} in the contract`).toBe(at(path));
    }
  });

  test("no name is listed twice, so a limit is pinned in one place", () => {
    const names = LIMITS.map(([name]) => name);
    expect(new Set(names).size).toBe(names.length);
  });

  test("a box is kept as far to the left and up as to the right and down", () => {
    for (const axis of ["x", "y"]) expect(at(`components.schemas.GraphPosition.properties.${axis}.minimum`)).toBe(-GRAPH_COORDINATE_MAX);
  });

  test("the number of kept positions is the one the contract's words say", () => {
    expect(at("paths./api/v1/graph/positions.post.description")).toContain(`more than ${GRAPH_POSITIONS_KEPT_MAX} at this level`);
  });

  test("a page size the pager offers is one the server serves", () => {
    const largest = at("components.parameters.PageSize.schema.maximum");
    expect(typeof largest).toBe("number");
    for (const size of PAGE_SIZE_OPTIONS) expect(size).toBeLessThanOrEqual(largest as number);
  });
});
