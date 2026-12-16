# The command palette

- **Spec**: [tests/command-palette.spec.ts](../tests/command-palette.spec.ts)
- **Actors**: the seed administrator (`admin@hypatia.local`)
- **Owns** (exclusive server-side state): nothing — it only navigates

## Scenario: the command palette jumps to pages and offers an administrator's quick action

1. The admin signs in and presses Ctrl K.
   - *Expected*: the palette opens with its **Jump to a page…** field.
2. They type "Users" and press Enter.
   - *Expected*: the **Users** page opens.
3. They open the palette again from the header trigger, type "Duplicates" and press Enter.
   - *Expected*: the browser is on `/duplicates` and shows the **Duplicates** heading.
4. They open the palette, type "New user" and choose the action.
   - *Expected*: the browser is on `/users/new`.
5. They open the palette and type text that matches nothing.
   - *Expected*: "Nothing found" is shown.
