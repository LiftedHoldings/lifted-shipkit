# Drop-in JavaScript shipping widget — integration guide

**Import Lifted ShipKit shipping into your own app or checkout.** `shipkit.js` is a dependency-free
drop-in widget: address entry, live multi-carrier rate compare, a 3-D Secure card step, and a
label/QR result — one script, no build step. It loads as a UMD global (`window.ShipKit`) via a
plain `<script>` tag — no bundler and no ES `import` required. Keep your app, your checkout, and
your stack; ShipKit owns only the rate → pay → label step, handing the finished label back
through callbacks. Copy-paste [framework snippets](#framework-snippets) for React, Vue, and
plain HTML are below.

There are two ways to run it, one API:

- **Self-host** — the widget talks to your own ShipKit backend.
- **ShipKit Managed** — the widget talks to Lifted's managed edge; you run no backend and
  hold no API keys. See [Managed tier](managed.md).

## Quickstart — 60 seconds

### Managed (no backend)

Drop one tag on the page. The `data-managed-key` attribute auto-initializes the widget.

```html
<div id="shipkit"></div>
<script src="https://shipkit.liftedholdings.com/js/shipkit.js"
  data-managed-key="pk_live_your_publishable_key"
  data-endpoint="https://shipkit.liftedholdings.com/api"
  data-from='{"name":"Your Store","street1":"410 Terry Ave N","city":"Seattle","state":"WA","zip":"98109","country":"US"}'
  data-mount="#shipkit" defer></script>
```

The `data-managed-key` is a **publishable** ShipKit `pk_live_…` key Lifted issues — safe to
embed in page source because the backend confines it to the customer flow. The widget sends
it as the `ShipKit-Api-Key` header on every call. Never put a **secret** `sk_…` key in the
browser. See [Authentication](authentication.md).

`data-mount` and `data-from` are both required. Auto-init is opt-in on `data-mount` — without
it the script loads and renders nothing. `data-from` is the address you ship **from**: carriers
cannot rate a parcel without an origin, so omitting it means every carrier rejects the shipment
and the buyer sees no rates. Supply it as JSON, or as discrete `data-from-street1`,
`data-from-city`, `data-from-state`, `data-from-zip`, `data-from-country` attributes.

Create a free account and get a managed key at **[liftedholdings.com/shipkit/start](https://liftedholdings.com/shipkit/start)** — no
merchant-account application.

### Self-host (your backend)

Serve `shipkit.js` from your ShipKit deployment (`/js/shipkit.js`) and point it at your API.

```html
<div id="ship"></div>
<script src="/js/shipkit.js"></script>
<script>
  ShipKit.init({
    mount: '#ship',
    endpoint: '/api',
    apiKey: 'pk_live_your_publishable_key'   // publishable widget key — sent as the ShipKit-Api-Key header
  });
</script>
```

That's it. The widget renders, verifies addresses, compares live rates, runs the 3-D
Secure card step, and shows the label with a scannable QR code. The browser widget uses a
**publishable** `pk_…` key (safe to expose); mint one with `KeygenKt --label=web-widget
--publishable`. Keep your **secret** `sk_…` key (the default scope) on the server only — see
[Authentication](authentication.md).

## Configuration

Pass options to `ShipKit.init(options)`, or set the `data-*` equivalents on the script tag.

| Option | `data-*` attribute | Type | Default | Description |
|---|---|---|---|---|
| `mount` | `data-mount` | string \| Element | — (required) | CSS selector or element to render into. |
| `endpoint` | `data-endpoint` | string | `/api` | Base path of your ShipKit backend. Self-host only. |
| `apiKey` | `data-api-key` | string | — | Self-host **publishable** ShipKit key (`pk_live_…`/`pk_test_…`) — safe in the browser. Sent as the `ShipKit-Api-Key` header. |
| `managedKey` | `data-managed-key` | string | — | Managed **publishable** ShipKit key (`pk_live_…`). Routes to the Lifted managed edge; omit `endpoint`. Also sent as `ShipKit-Api-Key`. |
| `theme` | `data-theme` | `'auto' \| 'light' \| 'dark'` | `'auto'` | Color theme. `auto` follows `prefers-color-scheme`. |
| `cardEntry` | `data-card-entry` | `'hosted-form'` | — (in-page Hosted Fields) | **In-page Hosted Fields is the default and needs no configuration.** Pass `'hosted-form'` only to force the older hosted-form iframe. See [Card entry: Hosted Fields](#card-entry-hosted-fields-opt-in). |
| `defaultCountry` | `data-default-country` | string | `'US'` | ISO country pre-filled in the address form. |
| `from` | — | object | — | Pre-fill the from-address (name, company, street1, city, state, zip, country, phone). |
| `parcel` | — | object | — | Pre-fill parcel dimensions (`length`, `width`, `height` in inches; `weight` in ounces). |
| `carriers` | `data-carriers` | string[] | all | Restrict the rate list to these carriers (e.g. `["USPS","UPS"]`). |
| `onQuote` | — | function | — | Called when rates are returned. See callbacks. |
| `onPurchase` | — | function | — | Called when a label is successfully purchased. |
| `onError` | — | function | — | Called on any error. |

Provide exactly one of `endpoint` (self-host) or `managedKey` (managed).

## Callbacks

Register callbacks in `init`, or add them later with `widget.on(event, handler)`.
`ShipKit.init` returns the widget instance.

```js
const widget = ShipKit.init({
  mount: '#ship',
  endpoint: '/api',

  // Fired each time rates are quoted for the entered shipment.
  onQuote({ shipmentId, rates }) {
    console.log(`${rates.length} rates for ${shipmentId}`);
  },

  // Fired once a label is bought (after 3-D Secure authorizes the card).
  onPurchase({ carrier, service, trackingCode, labelUrl, qrCodeUrl, trackingUrl }) {
    console.log('Bought', carrier, service, '→', trackingCode);
  },

  // Fired on any failure: address, rating, payment, or purchase.
  onError({ stage, message }) {
    console.warn('ShipKit error at', stage, '-', message);
  }
});
```

### Callback payloads

| Event | Payload | Fired when |
|---|---|---|
| `onQuote` | `{ shipmentId, rates: Rate[] }` | Rates are returned for the entered shipment. |
| `onPurchase` | `{ carrier, service, trackingCode, labelUrl, qrCodeUrl, trackingUrl }` | Payment is authorized and the label is bought. `trackingUrl` may be `null`. |
| `onError` | `{ stage: 'address' \| 'rates' \| 'payment' \| 'purchase', message }` | Any step fails. |

A `Rate` is `{ id, carrier, service, rate, currency, delivery_days }`.

One more event has no `on…` init shorthand and is only reachable through
`widget.on(...)`:

| Event | Payload | Fired when |
|---|---|---|
| `cardEntryFallback` | `ShipKitError` (`.stage`, `.message`, `.detail`) | In-page Hosted Fields could not run and the widget dropped to the hosted form. See [Card entry: Hosted Fields](#card-entry-hosted-fields-opt-in) — on a terminal that forces 3-D Secure this is an outage, not a graceful degrade. |

## Instance methods

`ShipKit.init(...)` returns the widget instance. It exposes:

```js
const widget = ShipKit.init({ mount: '#ship', endpoint: '/api' });

// subscribe: 'quote' | 'purchase' | 'error' | 'cardEntryFallback'
widget.on('purchase', handler);
widget.destroy();                 // unmount, remove listeners, and release the mount node
```

## Theming

The widget is styled entirely with CSS custom properties (the `--sk-*` variables), scoped to
its root. Override any of them to match your brand — no build step, no `!important`. The
defaults map to the Lifted design system's blue brand.

```css
#ship {
  --sk-accent: #2E6BFF;         /* primary actions (Lifted blue) */
  --sk-accent-hover: #5AA6FF;
  --sk-accent-deep: #1E4FD6;
  --sk-secure: #19C7F5;         /* 3-D Secure trust / secured accent (cyan) */
  --sk-success: #00E18C;
  --sk-bg: #0B1020;             /* page (ink-900) */
  --sk-surface: #141D31;        /* card (ink-800) */
  --sk-border: #202C46;         /* raised / border (ink-700) */
  --sk-text: #EFF3F9;           /* strong body (mist-100) */
  --sk-muted: #6B7C9C;          /* muted (slate-400) */
  --sk-radius: 12px;
  --sk-font: 'Inter', ui-sans-serif, -apple-system, "Segoe UI", Roboto, sans-serif;
  --sk-font-mono: 'JetBrains Mono', ui-monospace, "SF Mono", Menlo, monospace;
}
```

The widget is accessible out of the box: labeled fields, visible focus states, and full
keyboard operation.

## Framework snippets

The widget is framework-agnostic — it renders into a plain DOM node. Mount it wherever your
framework gives you a stable element.

### Plain HTML

```html
<div id="ship"></div>
<script src="/js/shipkit.js"></script>
<script>
  ShipKit.init({ mount: '#ship', endpoint: '/api', apiKey: 'pk_live_your_publishable_key' });
</script>
```

### React

`shipkit.js` is a UMD global, not an ES module — load it once with a `<script src="/js/shipkit.js">`
tag in your HTML (or inject it), then use `window.ShipKit`.

```jsx
import { useEffect, useRef } from 'react';
// Load shipkit.js via <script src="/js/shipkit.js"> in your page; it attaches window.ShipKit.

export function ShipWidget({ onPurchase }) {
  const ref = useRef(null);

  useEffect(() => {
    const widget = window.ShipKit.init({
      mount: ref.current,
      endpoint: '/api',
      apiKey: 'pk_live_your_publishable_key',
      onPurchase
    });
    return () => widget.destroy();
  }, [onPurchase]);

  return <div ref={ref} />;
}
```

### Vue 3

Load `shipkit.js` with a `<script src="/js/shipkit.js">` tag in your page (it attaches
`window.ShipKit`), then:

```vue
<script setup>
import { onMounted, onBeforeUnmount, ref } from 'vue';

const el = ref(null);
let widget;

onMounted(() => {
  widget = window.ShipKit.init({
    mount: el.value,
    endpoint: '/api',
    apiKey: 'pk_live_your_publishable_key',
    onPurchase: (r) => console.log('bought', r.trackingCode)
  });
});

onBeforeUnmount(() => widget?.destroy());
</script>

<template>
  <div ref="el"></div>
</template>
```

### Next.js (App Router)

The widget is a UMD global, so load it with `next/script` (not `import`) inside a
Client Component. `strategy="afterInteractive"` loads it after hydration and
fires `onLoad` when `window.ShipKit` is ready.

```jsx
'use client';
import { useEffect, useRef, useState } from 'react';
import Script from 'next/script';

export default function ShipWidget({ managedKey }) {
  const ref = useRef(null);
  const [ready, setReady] = useState(false);

  useEffect(() => {
    if (!ready || !ref.current) return;
    const widget = window.ShipKit.init({ mount: ref.current, managedKey });
    return () => widget.destroy();
  }, [ready, managedKey]);

  return (
    <>
      <Script src="https://shipkit.liftedholdings.com/js/shipkit.js"
              strategy="afterInteractive" onLoad={() => setReady(true)} />
      <div ref={ref} />
    </>
  );
}
```

### Svelte

```svelte
<script>
  import { onMount, onDestroy } from 'svelte';
  let mount, widget;
  onMount(() => { widget = window.ShipKit.init({ mount, endpoint: '/api', apiKey: 'pk_live_…' }); });
  onDestroy(() => widget?.destroy());
</script>

<div bind:this={mount}></div>
```

### TypeScript

Copy [`shipkit.d.ts`](../src/main/resources/public/examples/shipkit.d.ts) into
your project (e.g. `types/shipkit.d.ts`) to get autocomplete and type-checking on
`ShipKit.init(...)`, the config union (`endpoint`+`apiKey` **xor** `managedKey`),
and the `Rate` / `PurchaseResult` / `QuoteResult` payloads. `window.ShipKit` is
then typed with no import; a full typed React wrapper is in
[`ShipWidget.tsx`](../src/main/resources/public/examples/ShipWidget.tsx).

### Server-side (Node / Express)

Buying labels from your own backend — order webhooks, an admin tool, a batch job
— uses the same [REST API](api.md) server-to-server with a **secret** `sk_…` key
(never the browser's publishable key). A complete worked example
([`server-node.js`](../src/main/resources/public/examples/server-node.js)) does
verify → create shipment → buy the cheapest rate:

```js
const res = await fetch(`${SHIPKIT_URL}/api/shipment/buy`, {
  method: 'POST',
  headers: { 'content-type': 'application/json', 'ShipKit-Api-Key': process.env.SHIPKIT_SECRET_KEY },
  body: JSON.stringify({ shipment_id: shipmentId, rate_id: rateId }),
});
```

For a card-secured, 3-D Secure purchase, drive the `/api/payment/*` flow from the
browser widget instead — 3DS needs the cardholder present.

### Copy-paste example files

Full, commented versions of every snippet above live in the repo — copy the one
you need:

| Framework | File |
|---|---|
| Plain HTML | [`examples/plain.html`](../src/main/resources/public/examples/plain.html) |
| Managed CDN | [`examples/cdn.html`](../src/main/resources/public/examples/cdn.html) |
| React | [`examples/ShipWidget.jsx`](../src/main/resources/public/examples/ShipWidget.jsx) |
| React + TypeScript | [`examples/ShipWidget.tsx`](../src/main/resources/public/examples/ShipWidget.tsx) |
| Next.js (App Router) | [`examples/ShipWidget.next.jsx`](../src/main/resources/public/examples/ShipWidget.next.jsx) |
| Vue 3 | [`examples/ShipWidget.vue`](../src/main/resources/public/examples/ShipWidget.vue) |
| Svelte | [`examples/ShipWidget.svelte`](../src/main/resources/public/examples/ShipWidget.svelte) |
| Node / Express (server-side) | [`examples/server-node.js`](../src/main/resources/public/examples/server-node.js) |
| TypeScript definitions | [`examples/shipkit.d.ts`](../src/main/resources/public/examples/shipkit.d.ts) |

## Card entry: Hosted Fields (opt-in)

By default the card step frames a Maverick-hosted payment form. ShipKit also ships an
**opt-in** alternative: **Hosted Fields**, where the card number, expiry, CVV and name
render *in your page* as gateway-owned cross-origin iframes and 3-D Secure runs in place.

Turn it on with one attribute (or one init option):

```html
<script src="https://shipkit.liftedholdings.com/js/shipkit.js"
  data-managed-key="pk_live_xxx"
  data-mount="#shipkit"
  data-from='{"street1":"1 Main St","city":"Austin","state":"TX","zip":"78701","country":"US"}'
  defer></script>
```

```js
// In-page fields are the default — nothing to configure.
ShipKit.init({ mount: '#ship', endpoint: '/api', apiKey: 'pk_live_…' });

// Force the older hosted-form iframe instead:
// ShipKit.init({ …, cardEntry: 'hosted-form' });
```

**Why it exists.** The hosted-form rail with forced 3-D Secure fails platform-side at
submit — the gateway rejects its own token and never issues the 3-D Secure check — so a
merchant on a forced-3DS terminal cannot complete a payment through it. Hosted Fields mints
its own short-lived token and runs the same forced 3-D Secure instead.

**What changes, and what does not.** Only card entry changes. The widget calls
`POST /api/payment/hosted-fields/session` instead of `POST /api/payment/session`; everything
after that is identical — the same server-computed amount, the same session id, the same
`payment/status` poll, and the same rule that a label is bought **only** when the server
reports `approved` **and** `three_ds.liability_shift === true`. A browser `submit.result`
event never buys anything.

**Requirements**

- **Your page must be served over HTTPS** (loopback `http://127.0.0.1:<port>` /
  `http://localhost:<port>` is accepted for local development). The minted token is bound to
  your exact `window.location.origin`.
- **Pin `SHIPKIT_CORS_ORIGINS`** to the origins that may embed the fields. This is
  **required** for the rail: the mint binds no amount, so an origin allowlist is the only
  thing stopping someone who lifts your publishable key — which is public by design — from
  running arbitrary-amount 3-D Secure charges on your terminal. The default `*` therefore
  **fails closed here**: it mints for the deployment's own `SHIPKIT_BASE_URL` origin only,
  whatever it may allow for ordinary CORS. Any other origin is refused with `403`.
- **Your CSP must allow the gateway** as a `script-src` and `frame-src` host. A blocked
  script is caught by its load error; a blocked `frame-src` is caught from the browser's
  own CSP violation report. Either way the widget **falls back to the hosted form** rather
  than showing empty boxes.

Every failure mode degrades to the hosted form: an older backend with no such route, an
unconfigured gateway, a refused origin, a blocked script, a blocked frame. Each one fires
the widget's **`cardEntryFallback`** event carrying the underlying error — subscribe to it.

> **The fallback is not a recovery on every terminal.** The hosted form's forced 3-D Secure
> fails platform-side at submit, which is the reason this rail exists. If your terminal
> **forces** 3-D Secure, a buyer who falls back cannot pay: treat `cardEntryFallback` as an
> alert, not a note. On terminals where 3-D Secure is optional the fallback completes
> normally.

**Building it yourself?** Call the endpoint with the buyer's browser `Origin`:

```
POST /api/payment/hosted-fields/session
ShipKit-Api-Key: pk_live_…
Origin: https://shop.example.com

{ "shipment_id": "shp_1a2b3c", "rate_id": "rate_aaa" }
```

```json
{
  "session_id": "sess_9f8e7d",
  "access_token": "eyJhbGciOi…",
  "script_url": "https://dashboard.maverickpayments.com/js/HostedFields.js",
  "external_id": "shipkit-1750000000000-sess_9f8e7d",
  "domain": "https://shop.example.com",
  "amount": "9.48",
  "subtotal": "9.48",
  "surcharge": { "enabled": false, "amount": "0.00", "percentage": "3.75", "fixed_cents": 15 },
  "currency": "USD",
  "expires_at": "2026-07-12T18:05:00Z"
}
```

Load `script_url`, then hand the SDK the token, the server's `amount` and `external_id`, and
five targets named exactly `cardNumber`, `cardExpiration`, `cardCvv`, `cardHolderName` and
`submit`. The token is single-use — mint a fresh one per payment. Listen for
`submit.result`; on `{result: true}` start polling `payment/status` and buy the label only
when the server approves it.

## How it maps to the API

Under the hood the widget calls the [REST API](api.md) in order: `address/verify` →
`shipment/create` (+ optional `shipment/smartrates`) → `payment/session` (or
`payment/hosted-fields/session` by default) → 3-D Secure tokenized
card entry → poll `payment/status` (server-verified) → `payment/purchase-label`.
You never touch card data — it is entered in Lifted Payments' hosted, tokenized fields. See
[3-D Secure explained](3d-secure.md).

## Next steps

- No backend? Use **[ShipKit Managed](managed.md)** and skip infrastructure entirely.
- Self-hosting? You need a 3-D Secure merchant account so payments settle to you —
  **apply at [liftedholdings.com/payments](https://liftedholdings.com/payments)**.

---

Maintained by Daniel Wilson Kemp · Lifted Holdings.
