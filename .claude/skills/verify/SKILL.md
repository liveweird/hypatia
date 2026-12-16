---
name: verify
description: Drive the hypatia SPA end-to-end with Playwright to observe a change working against the local dev stack. Use after nontrivial frontend/backend changes, before committing.
---

# Verifying changes end-to-end

## Handle

The surface is the SPA in a browser. Use the running local dev stack: `docker compose up postgres` + `./gradlew :server:run` + `cd web && npm run dev`, then drive `http://localhost:5183` (Vite serves the edited source with HMR; `/api` proxies to :8092). Check what is already up first: `lsof -nP -iTCP:8092 -iTCP:5183 -sTCP:LISTEN`. Reuse a healthy stack, and remember that stray `:server:run` JVMs hold :8092. The ports avoid Lettuce's (8080, 5173, 5432), so check WHICH app answers before concluding anything.

Playwright is installed in `e2e/node_modules`; a scratch script can import it directly:

```js
import { chromium } from "/<repo>/e2e/node_modules/playwright/index.mjs";
```

Chromium is already installed for the e2e suite.

For a change that would alter the running workspace (a migration, an authentication change), use a separate disposable Compose project instead: override all container names, published ports and the app image tag, confirm its database volume is separate, then point Playwright's `E2E_BASE_URL` at it. Never run a migration against the user's dev volume just to verify it. Afterwards remove only that project's containers, network and volume.

## Drive recipe (gotchas that cost time)

- **Leftover sessions block the login form.** While `hypatia.auth.*` localStorage keys exist, `RedirectIfAuthed` bounces `/login` to the home page and a `fill()` waits out its whole timeout. Clear first (the `e2e/tests/helpers.ts` approach): `await page.goto("/login"); await page.evaluate(() => localStorage.clear()); await page.goto("/login");`.
- **Mantine locators:** `getByLabel(/password/i)` is a strict-mode violation (it also matches the visibility toggle). Use `getByRole("textbox", { name: ... })`.
- **Login:** seed admin `admin@hypatia.local` / `changeme`. Five consecutive failed logins for one email lock that account for 15 minutes (in memory; restarting the server clears it).
- **Language probe:** switch with the header Language menu on a throwaway account. The language is stored locally (`hypatia.lang`) and on the user, and login/refresh restores the server value, so setting the local key alone is not a persistence probe. Never change the seed admin's language during parallel tests.
- **Lazy-route fill race (production bundle):** after clicking a link, `waitForURL` can pass while the old page is still rendered (the URL flips before the lazy chunk mounts). A locator that matches fields on both pages then fills the old page's input. `waitFor()` an element unique to the target page before filling.
- **Rate-limit self-interference:** `/login` and `/refresh` have per-IP token buckets (login 10/min in production mode, lifted to 1000/min in development mode; refresh 30/min). Curl probes against them eat the budget of the Playwright run that follows: probe readiness with `GET /healthz` instead, or restart the app to reset the in-memory buckets.

## Cleanup

The app creates real users, databases, links and classifications. Give fixtures a recognizable unique marker and remove them through their normal APIs. The e2e suite owns and cleans its per-run records. Never delete the development volume (it holds the encrypted connection passwords and the metadata people entered) or change the seed admin.
