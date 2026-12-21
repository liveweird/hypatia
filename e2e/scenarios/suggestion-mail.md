# The mail about waiting suggestions, switched on by the person themselves

- **Spec**: [tests/suggestion-mail.spec.ts](../tests/suggestion-mail.spec.ts)
- **Actors**: a throwaway regular user, and the seed administrator through the API
- **Owns** (exclusive server-side state): the regular user (an `e2e` marker in its email), deleted in `finally`; nothing else. The mail
  itself is not asserted: it waits an hour for a suggestion and at most once a day, which the server tests pin with an injected clock.

## Scenario: a person switches on the mail about waiting suggestions for themselves, it survives a reload, and nobody else can do it for them

1. The user signs in and opens Suggestions.
   - *Expected*: a switch "Email me when suggestions are waiting" is at the foot of the page, enabled once the choice is read, off,
     described by "At most once a day, and only when something new waits."
2. The user turns it on.
   - *Expected*: `PUT /api/v1/users/{id}/suggestion-mail` answers `204` at once and the switch is on.
3. The page is reloaded.
   - *Expected*: the switch is on, and `GET /api/v1/users/{id}` says `suggestionMail: true`.
4. The administrator tries to turn it off for the user through the API.
   - *Expected*: `403`: an administrator may not sign somebody up or take them off; the switch is still on.
5. The window becomes 390 px wide.
   - *Expected*: the switch is visible and the page does not scroll sideways.
6. The user turns it off and reloads.
   - *Expected*: the switch is off (after it was enabled again, so that "off" is the server's word and not a switch still loading).
