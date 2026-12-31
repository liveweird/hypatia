# The switches of agent access and telemetry

- **Spec**: [tests/switches.spec.ts](../tests/switches.spec.ts)
- **Actors**: the seed administrator (`admin@hypatia.local`)
- **Owns** (exclusive server-side state): the two **switches** of the stack, agent access and telemetry, each put back as it was
  found in `afterEach`, also when the journey fails; one read-scope integration client, revoked in `finally`. A switch is one
  setting of the whole stack, so the file is the Playwright project `switches`: it runs after `chromium`, one test at a time,
  and never beside a journey of agents or of the telemetry panel.

Both journeys skip, with a reason, on a stack that is not the suite's to set ([README](../README.md), "Toadie", says which one
is); in CI they fail instead.

## Scenario: an administrator turns agent access off, which stops a key that works, and on again, which lets the same key work

*Starts with agent access on. A key of the journey's own works over MCP.*

1. The admin opens **Settings** from the menu and, at phone width, turns **Allow agent access** off.
   - *Expected*: the question "Turn off agent access?" says that a number of active API keys, one or more, stop working, and
     that keys are kept; its buttons are on the screen, the page is no wider than it, and the question passes an axe scan.
2. They press **Cancel**.
   - *Expected*: the switch is still on, no save was sent and the key still works.
3. They turn it off and confirm with **Turn off**.
   - *Expected*: "Agent access turned off", the switch and its card read off, the page passes an axe scan, and the key gets
     `404`.
4. They follow the card's link to **Integration clients**.
   - *Expected*: the notice "Agent access is off", also at phone width, where its link is on the screen and the page is no
     wider than it; the page passes an axe scan.
5. They follow the notice's link, "Turn it on in Settings", turn the switch on at phone width and confirm with **Turn on**.
   - *Expected*: they are on Settings; the question "Turn on agent access?" says that a number of active API keys, one or more,
     work at once, its button is on the screen, the page is no wider than it, and the question passes an axe scan; then "Agent
     access turned on", and the same key works again with no restart.
6. They open Integration clients from the menu.
   - *Expected*: there is no notice.

## Scenario: an administrator turns telemetry off, the telemetry panel says so and leads to Settings, and on again it no longer does

*Starts with telemetry on.*

1. The admin opens the telemetry panel from the account menu.
   - *Expected*: its sections are there, and nothing says that telemetry is off.
2. They open **Settings** from the menu and turn **Collect telemetry** off.
   - *Expected*: "Telemetry turned off", no question before it, the card reads off, and the panel beside the page says
     "Telemetry is off" and that the figures collected earlier stay.
3. They go to the Overview and reload.
   - *Expected*: the panel still says so, and passes an axe scan.
4. They follow the panel's link, "Turn it on in Settings", and turn the switch on.
   - *Expected*: they are on Settings; "Telemetry turned on", and the panel no longer says that it is off.
5. They reload the page.
   - *Expected*: the panel does not say that telemetry is off, nor that a process has stopped reporting.

## Not covered here (and why)

- **A person who is no administrator** has neither the Settings entry nor the page: `mail-settings.spec.ts`; the API's `403`:
  server-tested.
- **A pause longer than three sample intervals**, after which the stale rule would have something to say: a journey does not
  wait that long; server-tested.
- **That nothing is collected while telemetry is off**, a call that runs while agent access is turned off, and a second
  instance following a switch: server-tested.
- **A dialog that fails to save**, and the Polish texts: the web tests.
