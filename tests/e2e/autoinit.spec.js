// ShipKit widget — script-tag auto-init (the managed copy-paste snippet).
// Author: Daniel Wilson Kemp — MIT.
//
// The managed tier is sold as "one script tag, no build step", so the snippet
// itself is the integration. These tests drive that path with no caller
// JavaScript at all: only data- attributes, exactly as a merchant pastes them.
//
// Regression guarded here: auto-init used to forward only mount/key/endpoint/
// theme, so a snippet-embedded widget shipped with NO origin address. EasyPost
// then refused to rate for every carrier, the widget surfaced "We could not
// verify that address", and the buyer re-typed a perfectly valid address
// forever. Rating is impossible without an origin, so the snippet must be able
// to carry one — and when it does not, the widget must say so plainly.

const { test, expect } = require('@playwright/test');
const path = require('path');
const { pathToFileURL } = require('url');

const FIXTURE = pathToFileURL(path.join(__dirname, 'fixtures', 'autoinit.html')).href;

const ADDRESS = {
  'Recipient name': 'Ada Lovelace',
  'Street address': '1600 Pennsylvania Ave NW',
  City: 'Washington',
  'State / Province': 'DC',
  'Postal code': '20500',
  Country: 'US'
};

async function open(page, mode) {
  await page.goto(`${FIXTURE}?mode=${mode}`);
  // Auto-init is asynchronous (the tag is appended on DOMContentLoaded).
  await expect(page.getByRole('button', { name: 'Verify & get rates' })).toBeVisible();
}

async function submitAddress(page) {
  for (const [label, value] of Object.entries(ADDRESS)) {
    await page.getByLabel(label, { exact: true }).fill(value);
  }
  await page.getByRole('button', { name: 'Verify & get rates' }).click();
}

// The ship-from the fixture declares, in either attribute form.
const EXPECTED_FROM = {
  name: 'ShipKit Store',
  street1: '410 Terry Ave N',
  city: 'Seattle',
  state: 'WA',
  zip: '98109',
  country: 'US'
};

for (const mode of ['json', 'discrete']) {
  test(`auto-init forwards the ship-from declared as ${mode} attributes`, async ({ page }) => {
    await open(page, mode);
    await submitAddress(page);

    // Rates rendered => the shipment carried an origin.
    await expect(page.getByRole('radiogroup', { name: 'Available shipping rates' }))
      .toBeVisible();

    const shipment = await page.evaluate(() =>
      window.__requests.find((r) => r.path === '/shipment/create')
    );
    expect(shipment, 'the widget never called /shipment/create').toBeTruthy();
    expect(shipment.body.from_address).toMatchObject(EXPECTED_FROM);
  });
}

test('a malformed data-from is ignored, and the discrete attributes still apply', async ({ page }) => {
  const consoleErrors = [];
  page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(m.text()); });

  await open(page, 'bad-json');
  await submitAddress(page);

  // Bad JSON must not take the widget down — the fallback attributes carry it.
  await expect(page.getByRole('radiogroup', { name: 'Available shipping rates' }))
    .toBeVisible();
  const shipment = await page.evaluate(() =>
    window.__requests.find((r) => r.path === '/shipment/create')
  );
  expect(shipment.body.from_address).toMatchObject({
    street1: '410 Terry Ave N', city: 'Seattle', state: 'WA', zip: '98109'
  });
  expect(consoleErrors.join('\n')).toContain('data-from is not valid JSON');
});

test('with no ship-from, the widget names the real fault instead of blaming the address', async ({ page }) => {
  const consoleErrors = [];
  page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(m.text()); });

  await open(page, 'none');
  await submitAddress(page);

  const alert = page.getByRole('alert');
  await expect(alert).toBeVisible();

  // The buyer is told setup is incomplete — NOT that their address is bad.
  await expect(alert).toContainText(/no ship-from address is configured/i);
  await expect(alert).not.toContainText(/could not verify that address/i);

  // The integrator gets the actionable fix, plus the raw carrier detail.
  const errors = consoleErrors.join('\n');
  expect(errors).toContain('data-from');
  expect(errors).toContain('origin zip code');

  // And it must not have silently advanced to rate selection.
  await expect(page.getByRole('radiogroup', { name: 'Available shipping rates' }))
    .toHaveCount(0);
});
