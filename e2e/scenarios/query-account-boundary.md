# Saved query account boundary

- **Spec**: [tests/query-account-boundary.spec.ts](../tests/query-account-boundary.spec.ts)
- **Actors**: the seed administrator and two throwaway regular users
- **Owns** (exclusive server-side state): its two throwaway users and user A's two saved queries
  (one private, one public); the editor's text is page state and never persisted

## Scenario: a private saved query stays with its author and a public one is shared read-only

1. The administrator creates two throwaway users. User A signs in and saves a private and a public
   query through the API, then opens **Query** and picks the private one.
   - *Expected*: the picker offers both, the editor shows the private text and **Rename or share**
     is available.
2. User A signs out and user B signs in in the same browser without clearing localStorage and opens
   **Query**.
   - *Expected*: the editor holds nothing of A's private text; the picker lacks the private query and
     lists the public one with its author; picking it fills the editor, shows "Saved by … Only they
     can change it." and offers neither **Rename or share** nor **Save changes**.
3. The journey reads and changes A's queries as B over the API.
   - *Expected*: A's private query is `404` for B, the public one reads `200`, but a `PUT` and a
     `DELETE` of it are `403`.
4. User A signs in again and deletes both queries; the administrator deletes both users.
