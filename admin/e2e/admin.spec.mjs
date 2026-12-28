import { expect, test } from '@playwright/test';
import { resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const dist = fileURLToPath(new URL('../build/dist/wasmJs/productionExecutable', import.meta.url));
const origin = 'http://127.0.0.1:18081';

// Read the packaged files under the API origin. Never follow a request to a live server.
test.beforeEach(async ({ context }) => {
  await context.route('**/*', async route => {
    const url = new URL(route.request().url());
    if (url.origin !== origin) return route.abort();
    if (url.pathname.startsWith('/api/')) return route.continue();
    const path = resolve(dist, decodeURIComponent(url.pathname.slice(1)) || 'index.html');
    if (!path.startsWith(dist + sep)) return route.abort();
    await route.fulfill({ path });
  });
});

// The accessibility tree mirrors Compose's canvas but doesn't accept pointer events.
async function tap(locator) {
  await expect(locator).toBeVisible();
  await expect(locator).toBeEnabled();
  await expect.poll(() => locator.evaluate(async element => {
    const before = JSON.stringify(element.getBoundingClientRect());
    for (let i = 0; i < 4; i++) await new Promise(requestAnimationFrame);
    return element.isConnected && JSON.stringify(element.getBoundingClientRect()) === before;
  })).toBe(true);
  await locator.click({ force: true });
}

async function enter(page, field, value) {
  await tap(field);
  await expect.poll(() => page.evaluate(() => document.activeElement?.shadowRoot?.activeElement?.tagName ??
    document.activeElement?.tagName)).toMatch(/INPUT|TEXTAREA/);
  await page.keyboard.insertText(value);
}

// ARIA text stays correct even if Skia draws the same missing-glyph box five times.
// Compare the amount of ink in the five full-width cells in the title screenshot.
async function verifyTitle(page, title) {
  const png = await title.screenshot();
  const ink = await page.evaluate(async base64 => {
    const bytes = Uint8Array.from(atob(base64), c => c.charCodeAt(0));
    const image = await createImageBitmap(new Blob([bytes], { type: 'image/png' }));
    const canvas = new OffscreenCanvas(image.width, image.height);
    const ctx = canvas.getContext('2d');
    ctx.drawImage(image, 0, 0);
    const pixels = ctx.getImageData(0, 0, image.width, image.height).data;
    const counts = [0, 0, 0, 0, 0];
    for (let i = 0; i < pixels.length; i += 4) {
      const x = i / 4 % image.width;
      if (pixels[i] < 160) counts[Math.floor(5 * x / image.width)]++;
    }
    return counts;
  }, png.toString('base64'));
  expect(Math.min(...ink)).toBeGreaterThan(10);
  expect(new Set(ink).size, '管理员登录 should show distinct glyphs').toBeGreaterThanOrEqual(4);
}

test('Chinese login renders and language preference survives reload', async ({ page }, info) => {
  const font = page.waitForResponse(r => r.url().endsWith('/font/star_music_ui.ttf'));
  await page.goto(origin);
  expect((await font).status()).toBe(200);
  const title = page.getByText('管理员登录', { exact: true });
  await expect(title).toBeVisible();
  await info.attach('Chinese login', { body: await page.screenshot(), contentType: 'image/png' });
  await verifyTitle(page, title);
  await tap(page.getByRole('button', { name: '切换语言' }));
  await expect(page.getByText('Admin sign-in', { exact: true })).toBeVisible();
  await page.reload();
  await tap(page.getByRole('button', { name: 'Switch language' }));
  await expect(title).toBeVisible();
});

test('Admin session restores, searches users and signs out', async ({ page }, info) => {
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('response', r => {
    const { pathname } = new URL(r.url());
    if (pathname.startsWith('/api/') && r.status() >= 400) errors.push(pathname + ' ' + r.status());
  });
  const button = name => page.getByRole('button', { name, exact: typeof name === 'string' });
  const fields = page.getByRole('textbox');
  const account = 'operator@example.test';
  const api = (path, status = 200) => page.waitForResponse(r =>
    new URL(r.url()).pathname === '/api/admin/' + path).then(r => expect(r.status()).toBe(status));

  await page.goto(origin);
  await expect(fields).toHaveCount(4);
  await enter(page, fields.nth(0), account);
  await enter(page, fields.nth(1), 'AdminUiTest!2026');
  await Promise.all([api('login'), api('overview'), tap(button('登录'))]);
  await expect(page.getByText(account, { exact: true })).toBeVisible();
  await expect(page.getByText(/用户：5（正常 5/)).toBeVisible();
  await info.attach('Overview', { body: await page.screenshot(), contentType: 'image/png' });

  await Promise.all([api('me'), api('overview'), page.reload()]);
  await expect(page.getByText(account, { exact: true })).toBeVisible();
  await Promise.all([api('users'), tap(button('用户'))]);
  await expect(button(/^a@example\.test /)).toBeVisible();
  await enter(page, fields.first(), 'limited@example.test');
  await Promise.all([api('users'), tap(button('搜索'))]);
  await expect(button(/^limited@example\.test /)).toBeVisible();
  await expect(button(/^a@example\.test /)).toHaveCount(0);
  await expect(page.getByText('共 1 位用户', { exact: true })).toBeVisible();
  await info.attach('User search', { body: await page.screenshot(), contentType: 'image/png' });

  await Promise.all([api('logout', 204), tap(button('退出'))]);
  await expect(button('登录')).toBeVisible();
  await page.reload();
  await expect(button('登录')).toBeVisible();
  await expect(button('退出')).toHaveCount(0);
  expect(errors).toEqual([]);
});
