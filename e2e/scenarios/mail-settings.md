# Outgoing mail on the Settings page

- **Spec**: [tests/mail-settings.spec.ts](../tests/mail-settings.spec.ts)
- **Actors**: the seed administrator (`admin@hypatia.local`), a throwaway regular user, a throwaway administrator whose language
  is Polish
- **Owns** (exclusive server-side state): the **from address** of the stack's mail settings, which the first journey changes and
  puts back in `finally`, also when it fails. Nothing else of the settings is ever saved (the other journeys need their mail:
  the second journey stops every save in the browser). Two throwaway regular users and one throwaway administrator, deleted in
  `finally`. Delivered messages remain in the Mailpit catcher; the journey finds its own by a from address no other run uses.

## Scenario: an administrator tests the typed mail settings, saves them, and the next mail leaves with the new from address

*Skips itself when Mailpit (`E2E_MAILPIT_URL`) is unreachable, or the stack's mail settings do not send to it (a stack the suite
may not set up). In CI it fails instead of skipping.*

1. The admin opens **Settings** from the menu and, on the card **Outgoing mail**, the dialog "Mail settings".
   - *Expected*: "Mail server" is chosen.
2. They type another from address and press **Send a test mail**.
   - *Expected*: "The mail server took the test mail"; Mailpit holds one message from that address, "Hypatia: test mail", to the
     admin's own address; the stored from address is still the old one.
3. They press **Save**.
   - *Expected*: the settings are saved at once, with no question about a missing test; "Mail settings saved", the dialog closes
     and the card names the new address.
4. They sign out and ask for a password reset for a throwaway user.
   - *Expected*: the reset mail comes from the new address, with no restart of anything.

## Scenario: a mail server that cannot be reached is said in words, and saving it is asked about first

1. The admin opens the dialog, types a mail server on a port where nothing listens, and presses **Send a test mail**.
   - *Expected*: "The test mail did not go", and that the mail server could not be reached.
2. They press **Save**.
   - *Expected*: the question "Save without a successful test?", with "Go back" and "Save anyway".
3. They press **Go back**.
   - *Expected*: the question is gone, the keyboard is back on Save, and what was typed is still there.
4. They press **Cancel**.
   - *Expected*: no save was sent and the settings are as they were.

## Scenario: a person who is no administrator gets neither the Settings entry nor the page

1. A throwaway regular user signs in.
   - *Expected*: the menu has Overview and no "Settings".
2. They type the address `/settings`.
   - *Expected*: they land on the Overview, there is no card "Outgoing mail", and the settings were never asked for.

## Scenario: the Settings page and the dialog of the mail settings speak Polish

1. An administrator whose language is Polish signs in, opens "Ustawienia" and the dialog "Ustawienia poczty", and chooses
   "Serwer pocztowy".
   - *Expected*: the page, the card, the dialog, its choices, fields and buttons are named in Polish.
2. They press "Anuluj".
   - *Expected*: the dialog closes.

## Not covered here (and why)

- **Switching mail off, choosing the application log, a server with a sign-in or TLS**: each would take the mail of every
  journey that runs beside this one; server-tested (`MailSettingsTest`, `MailCheckTest`, `SmtpMailerTest`) and unit-tested in the
  SPA (`MailSettingsModal.test.tsx`).
- **The `403` of the API for a regular user**: server-tested.
- **A phone and the accessibility scan of the page**: `responsive-layout.spec.ts` and `accessibility.spec.ts`.
