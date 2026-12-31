# Single sign-on set on the Settings page

- **Spec**: [tests/sso-settings.spec.ts](../tests/sso-settings.spec.ts)
- **Actors**: the seed administrator (`admin@hypatia.local`); throwaway regular users who sign in through single sign-on, each in a
  browser of their own; a throwaway administrator whose language is Polish; identities of the stub provider that have no account
- **Owns** (exclusive server-side state): the stack's **single sign-on settings**, one row for the whole stack. After each journey,
  also a failed one, they are as the global setup leaves them (`putBackSso` in `tests/ssoSetup.ts`: the stub's values, tested,
  switched on, accounts made at a first sign-in); another identity provider is never replaced. Throwaway users, deleted in
  `finally`, together with any account a failed journey made for an address that should have got none. The mail settings are only
  read (their public address). Because other journeys sign in through single sign-on, the file belongs to the Playwright project
  `switches`: it runs after `chromium`, one test at a time.

*Needs the stack to run with the SSO overlay (`e2e/compose.sso.yaml`) and to be the suite's to set ([README](../README.md),
"Toadie", says which one is); otherwise each journey skips, and in CI it fails instead.*

## Scenario: the card says what single sign-on is on with, and a change of the scopes waits for a test sign-in that passes

1. The admin opens **Settings** from the menu.
   - *Expected*: the card **Single sign-on** reads "On", says that the sign-in page offers "Sign in with Okta", names the label,
     that every domain is admitted, that an account is created at the first sign-in, the provider and who tested it; nothing
     waits for a test; the page passes an axe scan.
2. They press **Edit single sign-on**.
   - *Expected*: the form holds the stored label, issuer, client ID, scopes, domains and account switch; the client secret is
     empty, "Leave empty to keep the stored one.", and the server's answer does not hold it; the redirect and sign-out addresses
     are made from the public address of the mail settings; at phone width the page is no wider than the screen and the dialog
     passes an axe scan.
3. They add a scope and press **Save**.
   - *Expected*: "Single sign-on settings saved"; the card says that changes wait for a test sign-in, that people go on signing
     in with the tested settings, and lists the scopes as what differs; it still reads "On".
4. In another browser a throwaway user signs in through **Sign in with Okta**.
   - *Expected*: they are in, and the provider was asked with the old scopes.
5. The admin presses **Test sign-in**, and on the stub's page continues as somebody who has no account.
   - *Expected*: the provider was asked with the new scopes and the redirect address shown before; the callback sends the browser
     to `/settings#sso_test=ok`, and the code leaves the address; "The test sign-in passed", nothing waits any more; the admin is
     signed in as before (the same session), no code was exchanged for a session and no account was created.

## Scenario: a sign-in cancelled at the provider and a wrong client secret are said in words and change nothing of what is in use

1. The admin types a wrong client secret in the form and saves.
   - *Expected*: changes wait for a test sign-in, and the client secret is what differs.
2. They press **Test sign-in** and choose **Cancel** on the stub's page.
   - *Expected*: "The test sign-in did not pass": the sign-in at the provider was cancelled, and what people sign in with did not
     change; the tested settings are as before.
3. They press **Test sign-in** again and continue on the stub's page.
   - *Expected*: the provider refused to exchange the sign-in for a token; changes still wait, single sign-on reads "On", the
     admin is still signed in, the tested settings are as before and the page passes an axe scan.
4. In another browser a throwaway user signs in through **Sign in with Okta**.
   - *Expected*: they are in.

## Scenario: with no accounts made at a first sign-in, somebody without one is refused and somebody who has one gets in

1. The admin turns **Create an account at the first sign-in** off in the form and saves.
   - *Expected*: the card says that no account is created; nothing waits for a test.
2. In another browser somebody who has no account signs in through **Sign in with Okta**.
   - *Expected*: they are back on the sign-in page, which says that they cannot sign in through single sign-on; the password form
     is there, nobody is signed in and no account was made.
3. In a third browser a throwaway user who has an account signs in the same way.
   - *Expected*: they are in.

## Scenario: switching single sign-on off and on asks first, and the button of the sign-in page follows

1. The admin opens **Settings** and turns **Offer single sign-on** off.
   - *Expected*: the question "Switch single sign-on off?" says that the sign-in page will offer the password only, and what
     becomes of accounts without a password; it passes an axe scan.
2. They press **Cancel**.
   - *Expected*: the switch is still on and no save was sent.
3. They turn it off and confirm with **Switch off**.
   - *Expected*: "Single sign-on switched off", the card reads "Off"; a sign-in page loaded anew has no "Sign in with Okta".
4. They turn it on again.
   - *Expected*: the question "Switch single sign-on on?" names the button the sign-in page will offer and how many
     administrators have a password, and passes an axe scan.
5. They confirm with **Switch on**.
   - *Expected*: "Single sign-on switched on", the card reads "On"; a sign-in page loaded anew offers the button.

## Scenario: the card and the form of single sign-on speak Polish and fit a narrow phone

1. An administrator whose language is Polish signs in and opens `/settings` at 360 px.
   - *Expected*: the card "Logowanie jednokrotne" says in Polish that it is on, its button and switch are named in Polish, the
     page is no wider than the screen and passes an axe scan.
2. They press "Edytuj logowanie jednokrotne".
   - *Expected*: the dialog, its fields, switch and buttons are named in Polish, the redirect address is shown, the secret is
     empty; the page is no wider than the screen, the dialog passes an axe scan and its buttons can be scrolled to.
3. They press "Anuluj".
   - *Expected*: the dialog closes.

## Not covered here (and why)

- **What a save and a switch-on refuse, a public address changed or emptied, admitted domains, another provider with linked
  accounts, the other ways a test can end, too many test starts**: server-tested (`SsoSettingsRulesTest`,
  `SsoSettingsServiceTest`, `SsoSettingsTestFlowTest`) and unit-tested in the SPA (`SsoSettingsCard.test.tsx`,
  `SsoSettingsModal.test.tsx`).
- **A person who is no administrator** has neither the Settings entry nor the page: `mail-settings.spec.ts`; the API's `403`:
  server-tested.
- **The card on the page as a whole** at phone width and in the accessibility walk: `responsive-layout.spec.ts` and
  `accessibility.spec.ts`, which open `/settings`; the dialog and the questions are checked here.
