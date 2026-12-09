import { spawn, execSync } from 'node:child_process';
import { createRequire } from 'node:module';
const { chromium } = createRequire(execSync('npm root -g').toString().trim() + '/')('playwright');
const server = spawn('node', ['/home/pengo/sync/dropbox/projects/batchi-chime-android/tools/preview.mjs', '8746'], { stdio: 'ignore' });
await new Promise((r) => setTimeout(r, 800));
try {
    const browser = await chromium.launch();
    const page = await browser.newPage({ viewport: { width: 375, height: 812 } });
    const errors = [];
    page.on('pageerror', (e) => errors.push(String(e)));
    await page.goto('http://localhost:8746/?fake-x8=locked#x8bt');
    await page.waitForTimeout(800);
    const label = () => page.locator('#bt-connect').innerText();
    const status = async () => (await page.locator('#panel-x8bt').innerText()).split('\n').filter((l) => l.trim())[4];
    const count = (name) => page.evaluate((n) => FakeHost.calls.filter((c) => c[0] === n).length, name);
    await page.locator('#bt-connect').click();
    await page.waitForTimeout(3500);
    console.log('A connected:', await status());
    // page hidden, as the browser reports it
    await page.evaluate(() => { Object.defineProperty(document, 'hidden', { configurable: true, get: () => true }); Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'hidden' }); document.dispatchEvent(new Event('visibilitychange')); FakeHost.hide(); });
    await page.waitForTimeout(4000);
    console.log('B hidden 4 s: host disconnects', await count('disconnect'), 'host', await page.evaluate(() => JSON.parse(X8NativeHost.state()).phase));
    await page.evaluate(() => { Object.defineProperty(document, 'hidden', { configurable: true, get: () => false }); Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'visible' }); document.dispatchEvent(new Event('visibilitychange')); FakeHost.show(); });
    await page.waitForTimeout(4000);
    console.log('C shown again:', await status(), '/', await label(), 'disconnects', await count('disconnect'));
    // attach(): host gets a connection the tab did not ask for
    const address = await page.evaluate(() => JSON.parse(X8NativeHost.state()).address);
    await page.locator('#bt-connect').click();
    await page.waitForTimeout(800);
    console.log('D disconnected:', await status(), '/', await label());
    await page.evaluate((a) => X8NativeHost.connect(a, ''), address);
    await page.waitForTimeout(1500);
    console.log('E host connected by itself, 1.5 s:', await status(), '/', await label());
    await page.waitForTimeout(3500);
    console.log('F 5 s:', await status(), '/', await label());
    // a Remote code, then a drop: the host unlocks from the page's list
    const lines = async () => (await page.locator('#panel-x8bt').innerText()).split('\n').filter((l) => l.trim()).slice(4, 8).join(' | ');
    await page.evaluate(() => { const d = X8BluetoothTab.devices; d.setCode(d.selected().id, '493817'); });
    await page.waitForTimeout(2500);
    const first = await page.evaluate(() => FakeX8.lastUnlockTime);
    console.log('G code set:', await lines());
    console.log('  codes sent to host:', JSON.stringify(await page.evaluate(() => FakeHost.calls.filter((c) => c[0] === 'codes').at(-1)[1])));
    await page.evaluate(() => { FakeHost.hide(); FakeX8.drop(); });
    await page.waitForTimeout(5000);
    const second = await page.evaluate(() => FakeX8.lastUnlockTime);
    console.log('H dropped while hidden: host', await page.evaluate(() => X8NativeHost.state()), 'unlock time later:', second > first);
    await page.evaluate(() => FakeHost.show());
    await page.waitForTimeout(4000);
    console.log('I shown:', await lines());
    console.log('errors', JSON.stringify(errors));
    await browser.close();
} finally { server.kill(); }
