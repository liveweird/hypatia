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
/** The name of a saved query: `SavedQueryRequest.name`. */
export const SAVED_QUERY_NAME_MAX = 100;

export const CLASSIFICATION_KEY_MAX = 63;
export const CLASSIFICATION_NAME_MAX = 100;
export const CLASSIFICATION_DESCRIPTION_MAX = 2000;
export const CLASSIFICATION_POSITION_MAX = 10000;

export const OWNER_KEY_MAX = 63;
export const OWNER_NAME_MAX = 100;
export const OWNER_CONTACT_MAX = 200;
export const OWNER_DESCRIPTION_MAX = 2000;

/** The most assets one bulk change takes: `AssetBulkMetadataRequest.assetIds`. */
export const BULK_ASSET_LIMIT = 500;

export const DATABASE_NAME_MAX = 100;
/** The host, the database name and the user of a connection: `DatabaseConnectionRequest`. */
export const CONNECTION_FIELD_MAX = 255;
export const CONNECTION_PASSWORD_MAX = 1000;

export const INTEGRATION_CLIENT_NAME_MAX = 100;
