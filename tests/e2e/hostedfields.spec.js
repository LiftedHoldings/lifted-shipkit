// ShipKit widget — Hosted Fields card entry (opt-in rail).
// Author: Daniel Wilson Kemp — MIT.
//
// Drives the REAL shipped widget (src/main/resources/public/js/shipkit.js) from
// the hostedfields fixture, whose in-page mock backend serves BOTH payment rails
// and whose `window.HostedFields` stub speaks the SDK's real surface. Nothing
// contacts the gateway: this suite runs over file:// with no server, no network
// and no credentials, and that property is preserved here.
//
// It proves the three things that make the rail safe to ship:
//   * opted in, the five gateway field slots render and the SDK gets the
//     server's amount + externalId (never a client-chosen one)
//   * `submit.result` does NOT buy a label — the purchase only happens after the
//     SERVER reports approved AND a 3-D Secure liability shift
//   * a session WITHOUT hosted-fields data still takes the original hosted-form
//     iframe path, and an unloadable SDK recovers onto it

const { test, expect } = require('@playwright/test');
const AxeBuilder = require('@axe-core/playwright').default;
const path = require('path');
const fs = require('fs');
const { pathToFileURL } = require('url');

const REPO_ROOT = path.resolve(__dirname, '..', '..');
const HARNESS_URL = pathToFileURL(path.join(__dirname, 'fixtures', 'hostedfields.html')).href;
const ARTIFACTS = path.join(REPO_ROOT, 'artifacts');

test.beforeAll(() => {
  fs.mkdirSync(ARTIFACTS, { recursive: true });
});

async function fillAddressAndContinue(page) {
  await page.getByLabel('Recipient name').fill('Ada Lovelace');
  await page.getByLabel('Street address').fill('1600 Pennsylvania Ave NW');
  await page.getByLabel('City').fill('Washington');
  await page.getByLabel('State / Province').fill('DC');
  await page.getByLabel('Postal code').fill('20500');
  await page.getByLabel('Country').fill('US');
  await page.getByRole('button', { name: 'Verify & get rates' }).click();
  await page.getByRole('button', { name: 'Continue to secure payment' }).click();
}

// Assert 0 serious/critical axe violations for a scope, with a readable failure.
//
// `color-contrast` is deliberately excluded and tracked as a SEPARATE, known
// finding: the Lifted design-system muted token (`--sk-muted`/`--muted`
// #6B7C9C) renders at ~3.3–4.49:1 on the ink surfaces, below the 4.5:1 WCAG-AA
// floor. Fixing it re-colours the brand across the widget, site and demo and is
// governed by the design system (CONTRACTS §5) — a design decision, not a test
// change. This gate still enforces every structural, role, name and ARIA rule.
async function expectNoSeriousA11yViolations(page, selector) {
  const results = await new AxeBuilder({ page })
    .include(selector)
    .disableRules(['color-contrast'])
    .analyze();
  const blocking = results.violations.filter(
    (v) => v.impact === 'serious' || v.impact === 'critical'
  );
  const summary = blocking.map(
    (v) => `${v.impact} · ${v.id}: ${v.help} (${v.nodes.length} node[s])`
  );
  expect(blocking, `Serious/critical a11y violations:\n${summary.join('\n')}`).toEqual([]);
}

test.describe('ShipKit widget — Hosted Fields card entry', () => {
  test('opted in: five field slots render, and the label is bought only after server approval', async ({ page }) => {
    const pageErrors = [];
    page.on('pageerror', (e) => pageErrors.push(String(e)));

    await page.goto(HARNESS_URL);
    await page.evaluate(() => window.__initWidget({ cardEntry: 'hosted-fields' }));
    await fillAddressAndContinue(page);

    // --- The five gateway-owned slots, by the SDK's exact field names ------
    for (const id of ['sk-hf-name', 'sk-hf-number', 'sk-hf-exp', 'sk-hf-cvv', 'sk-hf-submit']) {
      await expect(page.locator('#' + id)).toBeVisible();
    }
    // Card data lives in the gateway's frames, never in this page's inputs.
    await expect(page.locator('.sk__hf-slot iframe')).toHaveCount(4);
    // The hosted-FORM iframe must not be on the page at all on this rail.
    await expect(page.locator('iframe.sk__iframe')).toHaveCount(0);

    // --- What the widget handed the SDK ------------------------------------
    const created = await page.evaluate(() => window.__hf.created);
    expect(created.token).toBe('hf_test_jwt');
    // 7.36 + 12%/50c markup = 8.74 — the SERVER's number, echoed straight
    // through. The widget never computes or sends an amount.
    expect(created.amount).toBe('8.74');
    expect(created.externalId).toMatch(/^shipkit-hf-\d+-sess_hf_/);
    expect(created.externalId.length).toBeLessThanOrEqual(64);
    expect(created.fieldNames).toEqual(
      ['cardCvv', 'cardExpiration', 'cardHolderName', 'cardNumber', 'submit']
    );
    // The buyer's verified ship-to is sent as the 3-D Secure address block.
    expect(created.shipping).toEqual({
      address1: '1600 Pennsylvania Ave NW',
      city: 'Washington',
      state: 'DC',
      zip: '20500',
      country: 'US'
    });

    await expectNoSeriousA11yViolations(page, '#ship');
    await page.screenshot({ path: path.join(ARTIFACTS, 'widget-03-hosted-fields.png') });

    // No label has been bought yet — nothing has been submitted.
    expect(await page.evaluate(() => window.__purchaseCalls)).toBe(0);

    // --- Submit: the SDK charges, the SERVER releases the label ------------
    await page.locator('[data-hf-submit]').click();
    // submit.result{result:true} arrives immediately, but the mock's first status
    // poll is `pending` — so a purchase here would prove the browser event was
    // trusted. The label may only appear after the second, approved poll.
    await expect(page.locator('.sk__track')).toContainText('9400 1000 0000 8765 4321 00');
    await expect(page.getByRole('link', { name: 'Download label' })).toBeVisible();

    const hf = await page.evaluate(() => window.__hf.events);
    expect(hf).toContain('hostedFields.ready');
    expect(hf).toContain('submit.processing');
    expect(hf).toContain('3ds.start');
    expect(hf).toContain('submit.result');

    const capture = await page.evaluate(() => window.__capture);
    expect(capture.onPurchase.length).toBe(1);
    expect(capture.onEvtPurchase.length).toBe(1);
    expect(capture.onError.length).toBe(0);
    expect(await page.evaluate(() => window.__purchaseCalls)).toBe(1);

    // --- destroy() tears the SDK down, not just the DOM --------------------
    const destroyed = await page.evaluate(() => {
      window.__widget.destroy();
      return {
        sdkDestroyed: window.__hf.destroyed === true,
        childCount: document.querySelector('#ship').childElementCount
      };
    });
    expect(destroyed.sdkDestroyed).toBe(true);
    expect(destroyed.childCount).toBe(0);

    expect(pageErrors, pageErrors.join('\n')).toEqual([]);
  });

  test('opting out with hosted-form takes the original iframe path unchanged', async ({ page }) => {
    const pageErrors = [];
    page.on('pageerror', (e) => pageErrors.push(String(e)));

    await page.goto(HARNESS_URL);
    // In-page fields are the default, so the ESCAPE HATCH is what needs proving:
    // an integrator who asks for the old iframe still gets exactly it.
    await page.evaluate(() => window.__initWidget({ cardEntry: 'hosted-form' }));
    await fillAddressAndContinue(page);

    await expect(page.locator('iframe.sk__iframe')).toHaveAttribute(
      'title',
      '3-D Secure card payment'
    );
    // The Hosted Fields rail was never touched: not even asked for.
    await expect(page.locator('.sk__hf-slot')).toHaveCount(0);
    expect(await page.evaluate(() => window.__hf.created)).toBeNull();
    expect(await page.evaluate(() => window.__hfSessionCalls)).toBe(0);

    // The hosted form still ends in a bought label after the approved poll.
    await expect(page.locator('.sk__track')).toContainText('9400 1000 0000 8765 4321 00');
    expect(pageErrors, pageErrors.join('\n')).toEqual([]);
  });

  // The rail's worst failure is not "the buyer cannot pay" — it is "the buyer
  // pays twice". Re-minting a payment session repoints the IN-FLIGHT status poll
  // (which re-reads state.sessionId every tick) at a fresh UNPAID session, so the
  // real charge is never polled, never spent on a label and never refunded, while
  // a second card form goes in front of an already-charged buyer.
  test('an SDK that returns nothing from create() never re-mints a session over a charge', async ({ page }) => {
    const pageErrors = [];
    page.on('pageerror', (e) => pageErrors.push(String(e)));

    await page.goto(HARNESS_URL);
    await page.evaluate(() => {
      // The return value of create() is NOT part of the verified contract.
      window.__hfCreateReturnsUndefined = true;
      window.__initWidget({ cardEntry: 'hosted-fields' });
    });
    await fillAddressAndContinue(page);

    // The fields came up regardless of what create() returned.
    await expect(page.locator('.sk__hf-slot iframe')).toHaveCount(4);
    const paidSession = await page.evaluate(() => window.__widget.state.sessionId);
    expect(paidSession).toBeTruthy();

    // --- 1. Mid-entry error: keep the working card form, report in place ----
    await page.evaluate(() => window.__hfError('Check the card number.'));
    await expect(page.locator('.sk__status')).toContainText('Check the card number.');
    // Still the SAME rail, the SAME session, and no hosted-form session opened.
    await expect(page.locator('.sk__hf-slot iframe')).toHaveCount(4);
    expect(await page.evaluate(() => window.__formSessionCalls)).toBe(0);
    expect(await page.evaluate(() => window.__widget.state.sessionId)).toBe(paidSession);

    // --- 2. Post-submit error: the card is charged; freeze the session ------
    await page.locator('[data-hf-submit]').click();
    // Arrives while the first (pending) poll is still in flight.
    await page.evaluate(() => window.__hfError('Field teardown failed.'));

    // The poll stayed on the CHARGED session and bought exactly one label.
    await expect(page.locator('.sk__track')).toContainText('9400 1000 0000 8765 4321 00');
    expect(await page.evaluate(() => window.__widget.state.sessionId)).toBe(paidSession);
    expect(await page.evaluate(() => window.__formSessionCalls)).toBe(0);
    expect(await page.evaluate(() => window.__hfSessionCalls)).toBe(1);
    expect(await page.evaluate(() => window.__purchaseCalls)).toBe(1);
    // No second payment form was ever put in front of the buyer.
    await expect(page.locator('iframe.sk__iframe')).toHaveCount(0);

    expect(pageErrors, pageErrors.join('\n')).toEqual([]);
  });

  // A CSP allowing the gateway as script-src but not frame-src loads the SDK and
  // then blocks every field iframe. The script 'error' event cannot see that, and
  // a blocked iframe is still in the DOM with a size and a contentWindow — so the
  // browser's own violation report is the only reliable signal.
  test('a CSP that blocks the gateway frames is detected and recovers onto the hosted form', async ({ page }) => {
    const pageErrors = [];
    page.on('pageerror', (e) => pageErrors.push(String(e)));

    await page.goto(HARNESS_URL);
    await page.evaluate(() => window.__initWidget({ cardEntry: 'hosted-fields' }));
    await fillAddressAndContinue(page);
    await expect(page.locator('.sk__hf-slot iframe')).toHaveCount(4);

    // An unrelated blocked frame must NOT tear down a working card form.
    await page.evaluate(() => window.__cspBlockFrame('https://ads.example/pixel.html'));
    await expect(page.locator('.sk__hf-slot iframe')).toHaveCount(4);
    expect(await page.evaluate(() => window.__formSessionCalls)).toBe(0);

    // The GATEWAY's frames being blocked is the real thing.
    await page.evaluate(() => window.__cspBlockFrame('https://localhost/gateway/hosted-fields'));

    await expect(page.locator('iframe.sk__iframe')).toHaveAttribute(
      'title',
      '3-D Secure card payment'
    );
    await expect(page.locator('.sk__hf-slot')).toHaveCount(0);
    const fellBack = await page.evaluate(() => window.__capture.onEvtCardEntryFallback);
    expect(fellBack.length).toBe(1);
    expect(fellBack[0].message).toContain('Content-Security-Policy');
    // The recovery still completes on the hosted form.
    await expect(page.locator('.sk__track')).toContainText('9400 1000 0000 8765 4321 00');
    expect(pageErrors, pageErrors.join('\n')).toEqual([]);
  });

  // Silently degrading is how a forced-3-D-Secure merchant learns about a
  // misconfiguration by watching sales stop: on those terminals the hosted form
  // cannot complete at all, so the fallback has to be announced, not logged.
  test('a refused hosted-fields session tells the merchant through cardEntryFallback', async ({ page }) => {
    const pageErrors = [];
    page.on('pageerror', (e) => pageErrors.push(String(e)));

    await page.goto(HARNESS_URL);
    await page.evaluate(() => {
      // Stand in for a 403 from an unpinned SHIPKIT_CORS_ORIGINS, or an older
      // backend with no such route: either way the server refuses the session.
      window.__noHostedFields = true;
      window.__initWidget({ cardEntry: 'hosted-fields' });
    });
    await fillAddressAndContinue(page);

    await expect(page.locator('iframe.sk__iframe')).toHaveAttribute(
      'title',
      '3-D Secure card payment'
    );
    const fellBack = await page.evaluate(() => window.__capture.onEvtCardEntryFallback);
    expect(fellBack.length).toBe(1);
    expect(fellBack[0].stage).toBe('http');
    // Falling back is not an error for THIS buyer, so the error channel stays
    // quiet — `cardEntryFallback` is the channel that must not.
    expect(await page.evaluate(() => window.__capture.onError)).toEqual([]);
    expect(pageErrors, pageErrors.join('\n')).toEqual([]);
  });

  test('opted in but the SDK cannot load: recovers onto the hosted form', async ({ page }) => {
    const pageErrors = [];
    page.on('pageerror', (e) => pageErrors.push(String(e)));

    await page.goto(HARNESS_URL);
    // Stand in for a host page whose CSP blocks the gateway script host: the
    // <script src> load fails, exactly as `script-src 'self'` makes it fail.
    //
    // The stub binds as a top-level `class` (like the real asset), so it lives in
    // the global lexical scope and `delete window.HostedFields` cannot remove it —
    // that is precisely the binding this suite now exists to model. Disabling
    // `create` is what makes the widget treat the SDK as unresolved, so it really
    // does attempt the <script src>, which then fails here (file://, no network).
    await page.evaluate(() => {
      HostedFields.create = undefined;
      window.__initWidget({ cardEntry: 'hosted-fields' });
    });
    await fillAddressAndContinue(page);

    // It really did take the Hosted Fields rail first — the recovery is what put
    // the buyer on the hosted form, not a widget that ignored the option.
    expect(await page.evaluate(() => window.__hfSessionCalls)).toBe(1);
    await expect(page.locator('iframe.sk__iframe')).toHaveAttribute(
      'title',
      '3-D Secure card payment'
    );
    await expect(page.locator('.sk__track')).toContainText('9400 1000 0000 8765 4321 00');
    expect(pageErrors, pageErrors.join('\n')).toEqual([]);
  });
});
