// The limits the web checks while a person types, as the contract states them (`documentation.yaml`: maxLength, maxItems, maximum).
// Typed by hand, one constant per contract field: `limits.test.ts` reads the contract and fails when either side moves alone.
// Limits that live beside their feature (`FILTER_TEXT_MAX_LENGTH`, `MAX_QUERY_LENGTH`, `DECISION_LIMIT`, `REASON_MAX`, the user form's)
// are pinned by the same test.

/** A description of an asset (and the text of a suggested description), in characters: `AssetMetadataRequest.description`. */
export const ASSET_DESCRIPTION_MAX = 10000;
/** The note of an origin: `AssetMetadataRequest.originNote`. */
export const ORIGIN_NOTE_MAX = 2000;
/** The note of a link: `LinkRequest.note`, `LinkUpdateRequest.note`. */
export const LINK_NOTE_MAX = 2000;
/** What Toadie allows of an entity's blueprint and identifier, and a note on a reference: `ToadieReferenceRequest`. */
export const TOADIE_BLUEPRINT_MAX = 100;
export const TOADIE_IDENTIFIER_MAX = 200;
export const TOADIE_NOTE_MAX = 2000;
/** The longest text the search of Toadie's entities takes. */
export const TOADIE_SEARCH_MAX = 200;
/** Both addresses of the connection to Toadie, and its key: `ToadieConnectionRequest`. */
export const TOADIE_ADDRESS_MAX = 2048;
export const TOADIE_API_KEY_MAX = 512;
/** The relations that mean use, and the name of one: `ToadieUsageRelations`. */
export const TOADIE_USAGE_RELATIONS_MAX = 20;
export const TOADIE_RELATION_NAME_MAX = 100;
/** The longest time between two readings of Toadie, in seconds (the shortest is the server's to say). */
export const TOADIE_REFRESH_MAX_SECONDS = 3600;
/** The mail settings: `MailSettingsRequest`, and the same of `MailSettingsTestRequest`. */
export const MAIL_HOST_MAX = 253;
export const MAIL_PORT_MAX = 65535;
export const MAIL_USERNAME_MAX = 320;
export const MAIL_PASSWORD_MAX = 1000;
export const MAIL_FROM_MAX = 254;
export const MAIL_PUBLIC_URL_MAX = 2048;
/** The single sign-on settings: `SsoSettingsRequest`. */
export const SSO_LABEL_MAX = 50;
export const SSO_ISSUER_MAX = 512;
export const SSO_CLIENT_ID_MAX = 255;
export const SSO_CLIENT_SECRET_MAX = 1000;
export const SSO_SCOPES_MAX = 500;
export const SSO_EMAIL_DOMAINS_MAX = 100;
export const SSO_EMAIL_DOMAIN_MAX = 253;
/** The name of a saved query: `SavedQueryRequest.name`. */
export const SAVED_QUERY_NAME_MAX = 100;
/** The name of saved filters: `SavedFilterRequest.name`. */
export const SAVED_FILTER_NAME_MAX = 100;

/** The most values of a list filter (`classification`, `owner`): `components.parameters.ClassificationFilter`, `OwnerFilter`. */
export const FILTER_LIST_MAX_ITEMS = 50;

export const CLASSIFICATION_KEY_MAX = 63;
export const CLASSIFICATION_NAME_MAX = 100;
export const CLASSIFICATION_DESCRIPTION_MAX = 2000;
export const CLASSIFICATION_POSITION_MAX = 10000;

export const OWNER_KEY_MAX = 63;
export const OWNER_NAME_MAX = 100;
export const OWNER_CONTACT_MAX = 200;
export const OWNER_DESCRIPTION_MAX = 2000;

/** The most classifications one asset holds: `AssetMetadataRequest.classificationIds`. */
export const ASSET_CLASSIFICATIONS_MAX = 50;
/** Why a result does not need a classification: `LineageExemptionRequest.note`. */
export const EXEMPTION_NOTE_MAX = 2000;

/** The most positions of one save of the graph's boxes: `GraphPositionsRequest.positions`. */
export const GRAPH_POSITIONS_PER_SAVE = 500;
/** How far from the middle a box can be kept, either way: `GraphPosition.x` and `y`. */
export const GRAPH_COORDINATE_MAX = 1_000_000;
/** The most databases one "back to automatic" names: `databaseId` of `DELETE /api/v1/graph/positions`. */
export const GRAPH_POSITIONS_FORGET_MAX = 100;
/** The most positions one person keeps at one level (the contract says so in words, not in a number it keeps). */
export const GRAPH_POSITIONS_KEPT_MAX = 5_000;

/** The most assets one bulk change takes: `AssetBulkMetadataRequest.assetIds`. */
export const BULK_ASSET_LIMIT = 500;

export const DATABASE_NAME_MAX = 100;
/** The host, the database name and the user of a connection: `DatabaseConnectionRequest`. */
export const CONNECTION_FIELD_MAX = 255;
export const CONNECTION_PASSWORD_MAX = 1000;
/** What one Redis import is held to, up to: `DatabaseConnectionRequest.scanMaxKeys` and `scanMaxSeconds`. */
export const SCAN_MAX_KEYS = 250_000;
export const SCAN_MAX_SECONDS = 300;
/** What an import is held to where none is set (the contract says so in words, not in a number it keeps). */
export const SCAN_DEFAULT_KEYS = 100_000;
export const SCAN_DEFAULT_SECONDS = 60;

export const INTEGRATION_CLIENT_NAME_MAX = 100;
/** The most databases one list of a key names: `seesDatabaseIds` and `changesDatabaseIds`. */
export const KEY_DATABASES_MAX = 1000;

/** The most steps a focused lineage walks to one side: `upstream` and `downstream` of `GET /api/v1/lineage`. */
export const LINEAGE_MAX_DEPTH = 10;
/** The most tables opened one by one on one side: `upstreamOfId` and `downstreamOfId` of `GET /api/v1/lineage`. */
export const LINEAGE_MAX_OPENED = 10;
/** The most paths one answer of `GET /api/v1/lineage/paths` lists: `LineagePathsResponse.paths`. */
export const LINEAGE_MAX_PATHS = 500;
/** The most rows the card of a column is answered with of what it is to check for. */
export const ASSET_LINEAGE_CHECKS_MAX = 200;
