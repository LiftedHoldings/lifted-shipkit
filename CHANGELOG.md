# Changelog

All notable changes to Lifted ShipKit are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed

- **In-page card fields never started in production** (2026-08-14) — the widget
  resolved the gateway SDK as `window.HostedFields`, but the shipped asset ends
  in a bare `class HostedFields { … }` with no assignment and no export. A
  top-level `class` binds in the global *lexical* scope: it resolves as an
  identifier and is never a property of `window` (only `var` and function
  declarations land there). The lookup therefore always yielded `undefined`, the
  rail reported "Secure card fields are unavailable", and every buyer was
  silently dropped onto the hosted form — which cannot complete 3-D Secure, so
  the fallback defeated the entire point of the feature. The SDK is now resolved
  by identifier with `window` kept as a fallback.

  The e2e suite passed throughout because its stub assigned
  `window.HostedFields`, a shape the real SDK never takes — the test was
  validating a fiction. The fixture now binds the stub as a top-level `class`,
  exactly as the gateway's asset does, and three tests fail without this fix.

### Added

- **In-page card fields with forced 3-D Secure are now the DEFAULT** (2026-08-13) — the
  managed snippet stays one script tag with no new attributes. The gateway's own
  hosted form cannot complete a 3-D Secure payment (it rejects its own JWT at
  submit), so the rail that works is the default rather than an opt-in. Any
  deployment that cannot run it — an older backend without the route, an
  unconfigured gateway, a page CSP that blocks the gateway frames — falls back to
  the hosted form automatically and reports it through the new `cardEntryFallback`
  event, so the worst case is exactly the previous behaviour. Force the old iframe
  with `data-card-entry="hosted-form"`.
- Minting is **not** gated on a registered origin. The token is bound to whichever
  origin the browser presents, which is what the SDK requires; the hosted-form rail
  has never gated on `Origin` either, so gating here would break every managed
  merchant without closing anything. Abuse stays bounded by the server-computed
  amount, the per-key+IP throttle, https-only origins, and forced 3-D Secure itself.
  An operator wanting a tighter perimeter still pins `SHIPKIT_CORS_ORIGINS`.

- **Hosted Fields card entry with forced 3-D Secure** (2026-08-12) — an
  **opt-in, additive** payment rail: `POST /api/payment/hosted-fields/session`
  mints a short-lived, origin-bound Hosted Fields access token and returns the
  browser SDK's asset URL, so the card number, expiry, CVV and cardholder name
  render **in the merchant's page** as gateway-owned cross-origin iframes and
  3-D Secure runs in place. Enable it in the widget with
  `data-card-entry="hosted-fields"` (or `cardEntry: 'hosted-fields'`).

  **Why:** the hosted-form rail with forced 3-D Secure fails platform-side at
  submit — the gateway rejects its own token (`could not validate jwt token`)
  and never issues the 3-D Secure check — so a merchant on a forced-3DS terminal
  could not complete a payment through it at all.

  Nothing about the existing rail changes. `POST /api/payment/session`,
  `/api/payment/status/{id}`, `/api/payment/return/{id}` and
  `/api/payment/purchase-label/{id}` are byte-identical, and the new endpoint
  writes the **same** session shape and `externalId` scheme, so status
  verification and label purchase work against it unchanged. The amount stays
  server-authoritative (rate + markup + surcharge, BigDecimal HALF_UP 2dp) and a
  client-sent amount is still ignored; a label is still bought **only** when the
  server reports `approved` **and** a 3-D Secure liability shift — a browser
  `submit.result` event buys nothing.

  The token's `domain` claim is taken from the request's `Origin` header (the
  SDK refuses a token whose claim is not byte-identical to
  `window.location.origin`), never from the body and never hardcoded. A missing
  or malformed `Origin` is a `400`; an origin outside `SHIPKIT_CORS_ORIGINS` is
  a `403`, so a lifted publishable key cannot mint tokens against the merchant's
  terminal from an attacker's site.

  **`SHIPKIT_CORS_ORIGINS` must be pinned to use this rail, and its default `*`
  fails CLOSED here** — an unpinned deployment mints only for its own
  `SHIPKIT_BASE_URL` origin. The mint binds no amount (Hosted Fields takes it in
  the browser), so the origin allowlist is the only server-side gate on a
  credential that authorizes a card charge, and a publishable key is public by
  design. `*` remains "any origin" for ordinary CORS, which only exposes JSON.
  The route is publishable-key safe and rate-limited alongside the other paid
  paths.

  A session opened on this rail is stamped `shipkit-hf-…` in its `externalId`
  (still `shipkit-`-prefixed, still inside the 64-character cap, no schema
  change). `/api/payment/purchase-label/{id}` reads that marker and makes
  gateway-amount reconciliation **mandatory** for those sessions: a transaction
  record whose amount this server cannot read refuses the buy with `402` instead
  of falling through. On this rail that comparison is the only thing binding the
  charge to the server-computed quote, so it may not fail open.

  Every failure mode degrades to the hosted form: an older backend with no such
  route, an unconfigured gateway, a refused origin, a CSP-blocked SDK script, or
  a CSP-blocked field iframe (caught from the browser's own violation report —
  a blocked frame is still in the DOM, so probing the elements proves nothing).
  Each one now fires a **`cardEntryFallback`** widget event carrying the
  underlying error. **Subscribe to it:** on a terminal that *forces* 3-D Secure
  the hosted form cannot complete, so for those merchants the fallback is an
  outage, not a graceful degrade.

- **`data-from` on the managed script tag** (2026-07-28) — the copy-paste
  snippet can now carry the address you ship **from**, as JSON
  (`data-from='{"street1":…,"city":…,"state":…,"zip":…,"country":"US"}'`) or as
  discrete `data-from-street1` / `data-from-city` / `data-from-state` /
  `data-from-zip` / `data-from-country` attributes. Malformed JSON is reported
  on the console and ignored rather than thrown, and the discrete attributes
  still apply. Auto-init previously forwarded only
  `mount`/`managedKey`/`endpoint`/`apiKey`/`theme`, so a snippet-embedded widget
  had **no way to declare an origin** — see Fixed.

- **Managed key provisioning** (2026-07-17) — a hosting control plane can now
  mint, list, and revoke tenant API keys remotely instead of requiring an SMS
  admin session: `POST /api/config/keys` (`{label ≤ 120 chars, scope: "pk"|"sk"
  (default sk), mode: "live"|"test" (default live)}`, `201` with the one-time
  `api_key` plaintext), `GET /api/config/keys` (metadata only — never plaintext
  or hashes), and `DELETE /api/config/keys/{id}` (idempotent; `404` for unknown
  ids, `already_revoked` flagged on repeats). Authenticated exclusively by the
  existing `SHIPKIT_MANAGED_CONFIG_TOKEN` bearer scheme (constant-time compare);
  when the variable is unset the surface is disabled — fail closed — and even a
  valid secret API key is refused, so in-band minting stays behind the
  admin-gated `/api/keys` routes.

### Fixed

- **A Hosted Fields error after the card was charged could charge the buyer
  twice** (2026-08-12) — the widget decided "did the card fields start?" from
  the value `HostedFields.create()` happened to return, which is not part of the
  gateway SDK's documented contract. Against an SDK that returns nothing, every
  later `hostedFields.error` looked like a start-up failure: the widget opened a
  **second, unpaid** payment session and overwrote `state.sessionId` underneath
  the in-flight status poll, so the real approved charge was never polled, never
  spent on a label and never refunded, while a fresh payment form went in front
  of an already-charged buyer. Initialization and submit are now tracked as
  explicit lifecycle state; nothing may re-mint a session once a submit has been
  observed.

- **A payment that was approved just after the charge window closed took the
  money and refused the label** (2026-08-12) — `purchase-label` enforced the
  30-minute window *before* verifying the payment, so a card submitted at 29:40
  whose issuer challenge completed at 30:20 got `410 expired` with no refund
  path and a "Start over" button that charged again. The window now gates stale
  **unpaid** sessions only: a session whose charge a fresh server-side
  verification proves is approved with a liability shift is bought regardless of
  the window. The repricing guard and the atomic idempotency claim are unchanged.

- **`SHIPKIT_CORS_ORIGINS=*` authorized Hosted Fields token minting for any
  origin** (2026-08-12) — see the rail's entry above. It now fails closed.

- **Hosted Fields token minting parsed the wrong response key** (2026-08-12) —
  `LiftedPaymentsClient.hostedFieldsToken` read `accessToken`/`token`, but the
  gateway returns the JWT as snake_case `access_token`. Every real mint would
  have failed with "Lifted Payments did not return a Hosted Fields token" while
  the camelCase test mock stayed green. `access_token` is now read first, the
  aliases are still tolerated, and `expires_at` is surfaced. A loopback http
  origin (`http://127.0.0.1:<port>` / `http://localhost:<port>`) is now accepted
  so local development can exercise the real flow; every other origin is still
  https-only.

- **Every 3-D Secure card payment ended on a raw `401`** (2026-07-28) — the
  gateway returns the cardholder to `GET /api/payment/return/{sessionId}` as a
  top-level browser navigation, and a browser redirect cannot carry a
  `ShipKit-Api-Key` header, but the route sat behind the API-key gate. So the
  last step of every hosted-form payment showed the buyer
  `{"success":false,"error":"Missing API key..."}` instead of the merchant's
  page. Observed in production against live terminal 863129. The route is now
  exempt, which is safe by construction: the handler authorizes nothing, ignores
  the entire (attacker-controllable) query string, and redirects to the
  configured `baseUrl` — a fixed value, so it is not an open redirect. The
  charge is still only ever confirmed server-side via the still-authenticated
  `/api/payment/status`. The exemption is scoped to the `{sessionId}` route: the
  bare prefix and every sibling under `/api/payment/` stay gated, asserted in
  the test.
- **The managed script-tag embed could never return rates** (2026-07-28) — the
  documented one-tag integration had no way to declare a ship-from, so every
  snippet-embedded widget sent a shipment with no origin. EasyPost rejected it
  for *every* carrier ("Unable to retrieve USPS rates without a valid origin zip
  code", "Missing ship from state province code", `from_address.zip: field
  required`), the rate list came back empty, and the buyer was told **"We could
  not verify that address"** — sending them to re-type a perfectly valid address
  indefinitely. Three separate faults, all fixed: auto-init now forwards a
  ship-from (see Added); the empty-rates path detects a missing origin and says
  so plainly, logging the actionable fix and the raw carrier detail to the
  console for the integrator; and the address step's error handler no longer
  reports *rating* failures as address-verification failures. Regression-covered
  by a new `tests/e2e/autoinit.spec.js`, which drives the script-tag path with
  no caller JavaScript — the path the previous suite never exercised, because
  its harness always passed `from` in code.
- **Published embed snippets pointed at a host that does not exist** — every
  README/docs/widget-header example loaded `cdn.liftedholdings.com/shipkit.js`
  (no DNS) with a literal `sha384-REPLACE_WITH_PUBLISHED_SRI_HASH` integrity
  attribute, which a browser treats as a hash mismatch and refuses to execute;
  several also omitted the `data-mount` that auto-init requires. They now show
  the real, working tag served from `shipkit.liftedholdings.com/js/shipkit.js`.
  No `integrity` hash is published for it: the managed widget is served from
  ShipKit's own origin and updated in place on release, so a pinned hash would
  break every embed on each deploy.
- **Postgres purchase claim for not-yet-persisted sessions** — the saved-card
  flow claims its idempotency lock before any session row exists; the Postgres
  store's UPDATE-based claim matched zero rows and reported every saved-card
  purchase as "already in progress", permanently. The claim is now an atomic
  claim-or-create, and the session upsert carries **every** money field
  (amount, gateway transaction id, shipment/rate context) so a session saved
  over the claim placeholder can no longer lose its charge record.
- **Numeric gateway ids normalized** — the gateway returns numeric transaction,
  vault-customer, vault-card, and billing ids; Gson decodes JSON numbers to
  `Double`, and the previous `toString()` fallback rendered `223668` as
  `"223668.0"` — a string that 404s every later `/payment/{id}` refund,
  capture, or verification lookup, and poisons persisted `vaultId` references.
  Whole numbers now render as plain integers everywhere an id is read.
- **Status polls never downgrade a persisted `approved` charge** — a
  verification read that returns `pending` (as it always does for a saved-card
  session, whose reference is a gateway transaction id) no longer stamps
  `pending` over a stored `approved`, closing a double-charge window on the
  saved-card retry path when a poll landed between a successful charge and a
  failed label buy. Purchase decisions still run on the fresh verification,
  unconditionally.

- **`verifyPayment()` externalId lookup route** now follows the gateway
  contract: `GET {gateway}/payments?filter[externalId]=…` (URL-encoded, Bearer
  auth) instead of the non-existent `/api/transaction?externalId=…` path. The
  reply is the standard `{items, _meta{totalCount}}` list envelope and the item
  is trusted **only when `_meta.totalCount == 1`** — a missing/malformed filter
  silently returns the full unfiltered transaction list, so any other count maps
  to `pending` (not-found semantics), with the exact-match `externalId` guard
  kept as defense-in-depth.
- **`capture()` partial shape** — a partial capture now sends a **top-level**
  `amount` (the old `partial:{amount}` object is rejected by the gateway), and
  split-shipment captures additionally send `partial:{sequence,total}` via the
  new `capture(transactionId, amount, sequence, total)` signature (`sequence`
  validated in `1..total`; `sequence`/`total` must come together with an
  `amount`).
- **Gateway error messages surfaced** — a non-2xx money-call reply now parses
  the gateway's `{name,message,code,status}` error envelope and includes its
  `message` in the thrown `IOException` (e.g. a 422 decline or
  duplicate-suspected reason) instead of the bare status code.

### Changed

- **`docs/managed.md` no longer claims per-key origin pinning** (2026-08-12) —
  embedding origins are pinned **per deployment** (`SHIPKIT_CORS_ORIGINS`); no
  per-key origin mechanism exists. On a shared managed edge the allowlist is the
  union of every tenant's domains, and the docs now say so.

- **Hosted-form path verified** — `/api/gateway/hosted-form` is now the
  verified default creation path per the gateway contract; the `UNVERIFIED`
  markers were removed from the client, docs, and `.env.example`, and the path
  remains overridable via `LIFTED_PAYMENTS_HOSTED_FORM_PATH`.
- **`LiftedPaymentsClient` KDoc** documents two gateway-contract behaviors:
  declines surface as HTTP 422 with no transaction id (record your own attempt
  row keyed by `externalId` before charging), and repeat same-card/same-amount
  attempts may 422 as duplicate-suspected — resolve via the externalId lookup
  before re-charging.

### Added

- **Managed-deployment hooks** — two optional, env-driven features for operators
  hosting ShipKit instances from a control plane; both OFF by default:
  - **Remote markup config**: `POST /api/config/markup` now also accepts a
    `{markup_pct, fixed_fee, card_fee_pct?}` percent-and-dollars body (bounds:
    0–100% / $0–$1000; `card_fee_pct` validated + echoed, not persisted) and,
    when `SHIPKIT_MANAGED_CONFIG_TOKEN` is set, an
    `Authorization: Bearer <token>` alternative to the `sk_` key — constant-time
    compare, scoped to that single endpoint, disabled (fail closed) when the
    variable is unset.
  - **Usage-event webhook** (`events/UsageEvents.kt`): when
    `SHIPKIT_EVENTS_WEBHOOK_URL` is set, every successful label purchase — the
    3-D Secure session path and the saved-card path — POSTs a `label.purchased`
    v1 envelope (money in integer cents; tenant identified by the caller's
    non-secret key prefix; no card data) with an optional
    `Authorization: Bearer $SHIPKIT_EVENTS_WEBHOOK_TOKEN`. Fire-and-forget on a
    background daemon thread with one retry; can never block or fail a
    purchase. Documented in `.env.example` and the README managed section.

- **Framework examples** in `src/main/resources/public/examples/`: Next.js
  (App Router, via `next/script`), Svelte, React + TypeScript (`ShipWidget.tsx`),
  a managed-CDN page (`cdn.html`), and a server-side Node/Express example
  (`server-node.js`) that buys labels with a secret key.
- **TypeScript type definitions** (`examples/shipkit.d.ts`) — typed
  `ShipKit.init(...)`, the `endpoint`+`apiKey` **xor** `managedKey` config union,
  and the `Rate` / `PurchaseResult` / `QuoteResult` payloads.
- **`docs/comparison.md`** — ShipKit vs raw EasyPost, Shippo/ShipEngine, and
  rolling your own; surfaced as a "How ShipKit compares" section in the README.
- **`docs/good-first-issues.md`** — a seeded set of scoped starter tasks, linked
  from the README and CONTRIBUTING.
- **Zero-credential "Try it now" path** at the top of `docs/quickstart.md` and a
  no-account callout in the README, pointing at the self-contained `demo/index.html`.

### Changed

- **`docs/api.md`** now documents the account-gated saved-card / frictionless
  routes (`POST /api/payment/save-card`, `POST /api/payment/charge-saved-card`),
  the tier gate (`GET /api/config/tier`), and the SMS admin-session handshake
  (`/api/verification/start` + `/check`, `X-Session-ID`), with matching rows in
  the endpoint-summary table. Fixed the `docs/authentication.md` "admin flow"
  link to resolve to that new section.
- **README** gains a table of contents, a live GitHub Actions CI badge and a
  Codecov badge (replacing the static build/coverage shields), a clarifier
  distinguishing the `/shippingtool` demo from the `/shipkit` signup host, and
  expanded framework-example pointers.
- **`docs/integration.md`** framework snippets expanded with Next.js, Svelte,
  TypeScript, and a server-side Node example, plus a copy-paste table linking
  every example file.

## [1.0.0] - 2026-01-01

Initial public release of ShipKit — the open shipping toolkit, secured by
Lifted Payments 3-D Secure.

### Added

- **Multi-carrier shipping** via EasyPost: address verification, live rate and
  SmartRates comparison, label purchase, batch, scan forms, customs, tracking,
  webhooks, and EndShipper support.
- **Card payments secured by Lifted Payments 3-D Secure** through the
  `LiftedPaymentsClient` abstraction — hosted-form card entry with a 3-D Secure
  authentication step and issuer liability shift on authenticated transactions.
- **API-key authentication.** Every `/api/*` route (except `GET /api/health` and
  the HMAC-verified `POST /api/webhook/easypost`) requires a `ShipKit-Api-Key`
  header (`sk_live_…`/`sk_test_…`); missing/invalid/revoked → `401 { "success": false, "error": … }`.
  Keys are crypto-secure, shown once, stored only as a SHA-256 hash, verified in
  constant time, and never logged (`security/KeyGenerator.kt`,
  `security/ApiKeyStore.kt` with in-memory + PostgreSQL `shipkit_api_keys`
  backends).
- **Key minting & management.** `shipkitKeygen` Gradle task
  (`./gradlew shipkitKeygen -Plabel=… [-Ptest]`) / `com.lifted.shipkit.KeygenKt`
  CLI, plus admin-gated `POST/GET/DELETE /api/keys` (mint / list / revoke).
- **OpenAPI 3.1 spec** at `openapi.yaml`, served at `GET /openapi.yaml`, with a
  self-contained (no external CDN) API reference at `GET /docs`.
- **Postman collection** (`shipkit.postman_collection.json`, Collection v2.1) covering
  every endpoint, with `ShipKit-Api-Key` auth wired at the collection level, example
  bodies, `{{baseUrl}}` / `{{apiKey}}` variables, and Shipping / Payments / Keys / Admin
  folders. Import instructions in the README.
- **Drop-in JS widget** (`shipkit.js`) — dependency-free UMD global
  (`window.ShipKit`), loaded with a `<script>` tag. Address entry and verify,
  live rate compare, buy-label, 3-D Secure card step, and label/QR result.
  Themeable via CSS custom properties. Callbacks: `onQuote`, `onPurchase`,
  `onError`. The `apiKey` (self-host) / `managedKey` (managed) option — and the
  `data-api-key` / `data-managed-key` script-tag attributes — are sent as the
  `ShipKit-Api-Key` header.
- **Three adoption tiers** (see `docs/tiers.md`): **(1) Self-host** — DIY, free
  MIT; bring your own EasyPost and your own 3-D Secure merchant account. **(2)
  Lifted 3-D Secure merchant account** — your checkout on our 3DS account, host
  it yourself or let us host it (both free); priced at 3.75% + $0.15/transaction
  + $25/month for the merchant account only, with the processing fee optionally
  surchargeable to the buyer. **(3) Fully managed** — one JS snippet on our rails
  (our 3DS + our EasyPost), free hosting, funded by a configurable markup on the
  shipping rate. Plus a custom integration / software-development option
  (support@liftedholdings.com).
- **Env-driven configuration** — every credential loads from the environment
  with safe, non-secret defaults or fail-fast. Documented in `.env.example`.
- **Pluggable label store** — in-memory by default, optional PostgreSQL
  backend (HikariCP pool, `sslmode=require`, `ON CONFLICT` upserts).
- **Optional Twilio SMS module** — off by default, no secrets required to run.
- **Documentation set:** tiers & pricing, quickstart, integration guide, managed
  tier, authentication, backend architecture, API reference, and a 3-D Secure
  explainer (including the underlying Maverick `/payment/sale` gateway contract
  and both hosted-fields and hosted-form card-capture models).
- **Self-contained demo** (`demo/index.html`) showcasing the widget and the
  payment security model.
- Docker and Docker Compose deployment, both env-driven and secret-free.
- Continuous integration: `./gradlew build` (build + tests) on every push and
  pull request.

[Unreleased]: https://github.com/LiftedHoldings/lifted-shipkit/compare/v1.0.0...HEAD
[1.0.0]: https://github.com/LiftedHoldings/lifted-shipkit/releases/tag/v1.0.0
