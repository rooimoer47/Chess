import { test, expect } from '@playwright/test';

// The server answers a missing file with index.html (SPA fallback), so a broken path would still be
// a 200: check content types, not just status codes.

interface ManifestIcon { src: string; sizes: string; type: string; purpose: string }

test('the manifest and its icons are served', async ({ page }) => {
  await page.goto('/');
  const href = await page.locator('link[rel="manifest"]').getAttribute('href');
  expect(href).toBeTruthy();

  const res = await page.request.get(href!);
  expect(res.ok()).toBe(true);
  const manifest = await res.json() as { name: string; display: string; start_url: string; icons: ManifestIcon[] };
  expect(manifest.name).toBe('Chessnuts');
  expect(manifest.display).toBe('standalone');
  expect(manifest.start_url).toBe('/');
  expect(manifest.icons.map(i => i.purpose)).toEqual(expect.arrayContaining(['any', 'maskable']));

  const appleIcon = await page.locator('link[rel="apple-touch-icon"]').getAttribute('href');
  const favicon = await page.locator('link[rel="icon"]').getAttribute('href');
  for (const [src, type] of [
    ...manifest.icons.map(i => [i.src, i.type]),
    [appleIcon!, 'image/png'],
    [favicon!, 'image/svg+xml'],
  ]) {
    const icon = await page.request.get(src);
    expect(icon.ok(), src).toBe(true);
    expect(icon.headers()['content-type'], src).toContain(type);
  }
});

test('Chromium considers the app installable', async ({ page }) => {
  await page.goto('/');
  await expect(page.locator('link[rel="manifest"]')).toHaveCount(1);
  const cdp = await page.context().newCDPSession(page);
  // Waits for the manifest to be fetched and parsed.
  const { url, errors } = await cdp.send('Page.getAppManifest');
  expect(url).toContain('/manifest.webmanifest');
  expect(errors).toEqual([]);
  const { installabilityErrors } = await cdp.send('Page.getInstallabilityErrors');
  expect(installabilityErrors).toEqual([]);
});
