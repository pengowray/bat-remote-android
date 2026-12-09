/* Tests app/src/main/assets/page/x8_bt_native.js with a stub of the app (X8NativeHost):
   node --test tools/test_native.mjs
   The phone page's x8_bt.js is read from ../batchi-chime, or from the folder in CHIME_DIR. */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import path from 'node:path';

const here = import.meta.dirname;
const chime = process.env.CHIME_DIR || path.join(here, '..', '..', 'batchi-chime');
for (const file of ['x8_remote.js', 'x8_bt.js']) vm.runInThisContext(readFileSync(path.join(chime, file), 'utf8'), { filename: file });
const B = globalThis.X8Bluetooth;
const nativeSource = readFileSync(path.join(here, '..', 'app', 'src', 'main', 'assets', 'page', 'x8_bt_native.js'), 'utf8');
const hex = (bytes) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
const tick = (ms = 5) => new Promise((resolve) => setTimeout(resolve, ms));
const ADDRESS = 'AA:BB:CC:DD:EE:FF';
const idle = { phase: 'IDLE', lock: 'UNKNOWN', address: null, name: '', epoch: 0, failure: null };
const ready = (epoch = 1, more = {}) => ({ phase: 'READY', lock: 'OPEN', address: ADDRESS, name: 'Portacapture X8', epoch, failure: null, ...more });
const during = (phase) => ({ ...idle, phase, address: ADDRESS });

/* A page with the bridge loaded and a stub app. `calls` lists what the bridge asked of the app. */
function page(start = idle, stored = null) {
    const calls = [];
    const kept = new Map();
    if (stored) kept.set('x8-devices', JSON.stringify(stored));
    const listeners = {};
    const button = { textContent: 'Connect to X8', clicks: 0, closest: (selector) => selector === '#bt-connect' ? button : null };
    button.click = () => { button.clicks += 1; (listeners.click || []).slice().forEach((listener) => listener({ target: button })); };
    class Storage {
        getItem(key) { return kept.has(key) ? kept.get(key) : null; }
        setItem(key, value) { kept.set(key, String(value)); }
    }
    let state = start;
    const host = {
        adapterOn: () => true,
        state: () => JSON.stringify(state),
        connect: (address, name) => calls.push(['connect', address, name]),
        choose: () => calls.push(['choose']),
        send: (id, packets) => calls.push(['send', id, packets]),
        disconnect: () => calls.push(['disconnect']),
        codes: (json) => calls.push(['codes', JSON.parse(json)]),
        openLog: () => calls.push(['openLog'])
    };
    Object.assign(globalThis, {
        X8NativeHost: host, Storage, localStorage: new Storage(), X8NativePage: undefined,
        document: {
            hidden: false,
            addEventListener: (name, listener) => { (listeners[name] = listeners[name] || []).push(listener); },
            getElementById: (id) => id === 'bt-connect' ? button : null
        }
    });
    vm.runInThisContext(nativeSource, { filename: 'x8_bt_native.js' });
    const P = globalThis.X8NativePage;
    const events = [];
    const handlers = { packet: (parsed) => events.push(parsed.type), disconnected: () => events.push('disconnected') };
    return {
        calls, events, handlers, button, P,
        set: (next) => { state = next; P.state(next); },
        /* An event of the user's on the page, with the tab's handler for it. */
        fire: (name, tabHandler) => { (listeners[name] || []).forEach((listener) => listener({ target: {} })); tabHandler(); },
        only: (name) => calls.filter((call) => call[0] === name)
    };
}

test('the tab is told Bluetooth is supported and whether it is on', async () => {
    page();
    assert.equal(B.supported(), true);
    assert.equal(await B.available(), true);
});

test('a press with a remembered X8 connects to its address', async () => {
    const p = page();
    const connecting = B.connect(p.handlers, { deviceId: ADDRESS });
    await tick();
    assert.deepEqual(p.only('connect'), [['connect', ADDRESS, '']]);
    p.set(during('CONNECTING'));
    p.set(ready());
    const link = await connecting;
    assert.equal(link.id, ADDRESS);
    assert.equal(link.name, 'Portacapture X8');
    assert.equal(link.chosen, false);

    const sending = link.send([B.batStatus(), B.batStream(true, true)]);
    const [, id, packets] = p.only('send')[0];
    assert.equal(packets, hex(B.batStatus()) + ',' + hex(B.batStream(true, true)));
    p.P.sent(id, null);
    await sending;

    const failing = link.send(B.batStatus());
    assert.equal(p.only('send')[1][2], hex(B.batStatus()));
    p.P.sent(p.only('send')[1][1], 'No credits from the X8.');
    await assert.rejects(failing, /No credits from the X8\./);
});

test('upload packets are refused before they reach the app', async () => {
    const p = page(ready());
    const link = await B.connect(p.handlers, { deviceId: ADDRESS });
    const upload = Uint8Array.from([0x44, 0x52, 0xf0, 0x41, 0x57, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
    await assert.rejects(link.send(upload), /never sent/);
    assert.equal(p.only('send').length, 0);
});

test('a press without a remembered X8 shows the list of X8s', async () => {
    const p = page();
    const connecting = B.connect(p.handlers, { deviceId: null });
    await tick();
    assert.deepEqual(p.only('choose'), [['choose']]);
    p.P.chosen(ADDRESS, 'Portacapture X8');
    await tick();
    assert.deepEqual(p.only('connect'), [['connect', ADDRESS, 'Portacapture X8']]);
    p.set(ready());
    assert.equal((await connecting).chosen, true);
});

test('closing the list of X8s is not a failure', async () => {
    const p = page();
    const connecting = B.connect(p.handlers, { deviceId: null });
    await tick();
    p.P.cancelled();
    await assert.rejects(connecting, { name: 'NotFoundError' });
    assert.equal(p.only('connect').length, 0);
});

test('a refused permission fails the press with the app\'s sentence', async () => {
    const p = page();
    const connecting = B.connect(p.handlers, { deviceId: ADDRESS });
    await tick();
    p.P.refused('This app is not allowed to use Bluetooth.');
    await assert.rejects(connecting, { name: 'Error', message: 'This app is not allowed to use Bluetooth.' });
});

test('an X8 that is not reached fails the press, and the next press offers the list', async () => {
    const p = page();
    const connecting = B.connect(p.handlers, { deviceId: ADDRESS });
    await tick();
    p.set(during('CONNECTING'));
    p.set({ ...idle, failure: 'The X8 did not respond to 3 tries.' });
    await assert.rejects(connecting, { name: 'SecurityError', message: 'The X8 did not respond to 3 tries.' });
});

test('a drop is reported, and the tab\'s reconnect waits for the app\'s', async () => {
    const p = page(ready());
    const link = await B.connect(p.handlers, { deviceId: ADDRESS });
    const waiting = link.send(B.batStatus());
    p.set(during('RECONNECTING'));
    assert.deepEqual(p.events, ['disconnected']);
    await assert.rejects(waiting, /ended/);
    await assert.rejects(link.send(B.batStatus()), /ended/);

    let again = null;
    B.connect(p.handlers, { deviceId: ADDRESS, knownOnly: true }).then((opened) => { again = opened; });
    await tick(50);
    assert.equal(again, null);
    assert.equal(p.only('connect').length, 0);
    p.set(ready(2));
    await tick();
    assert.equal(again.id, ADDRESS);
    assert.deepEqual(p.events, ['disconnected']);
});

test('after Disconnect in the notification the tab\'s reconnect fails and starts nothing', async () => {
    const p = page(ready());
    await B.connect(p.handlers, { deviceId: ADDRESS });
    p.set(idle);
    assert.deepEqual(p.events, ['disconnected']);
    await assert.rejects(B.connect(p.handlers, { deviceId: ADDRESS, knownOnly: true }), { name: 'NetworkError' });
    assert.equal(p.only('connect').length, 0);
});

test('packets reach the tab parsed, until the connection ends', async () => {
    const p = page(ready());
    const link = await B.connect(p.handlers, { deviceId: ADDRESS });
    const transport = '4452202000810000000000000000';
    p.P.packets([transport, transport]);
    assert.deepEqual(p.events, ['transport', 'transport']);
    /* The tab's own handler for a press of Disconnect. */
    document.addEventListener('click', () => link.disconnect());
    p.button.click();
    assert.deepEqual(p.only('disconnect'), [['disconnect']]);
    p.P.packets([transport]);
    assert.deepEqual(p.events, ['transport', 'transport', 'disconnected']);
});

test('shown again on the same connection, the page asks for everything once more', async () => {
    const p = page(ready());
    await B.connect(p.handlers, { deviceId: ADDRESS });
    p.P.shown(ready());
    assert.equal(p.only('send').length, 1);
    assert.equal(p.only('send')[0][2], B.startUpRequests().map(hex).join(','));
    assert.deepEqual(p.events, []);
});

test('shown again on a new connection, the tab is told of the drop', async () => {
    const p = page(ready());
    await B.connect(p.handlers, { deviceId: ADDRESS });
    p.P.shown(ready(2));
    assert.deepEqual(p.events, ['disconnected']);
    assert.equal(p.only('send').length, 0);
    const link = await B.connect(p.handlers, { deviceId: ADDRESS, knownOnly: true });
    assert.equal(link.id, ADDRESS);
});

test('Disconnect pressed while the tab waits to reconnect ends the app\'s tries', async () => {
    const p = page(ready());
    await B.connect(p.handlers, { deviceId: ADDRESS });
    p.set(during('RECONNECTING'));
    const again = B.connect(p.handlers, { deviceId: ADDRESS, knownOnly: true });
    /* The tab's own handler calls nothing of the bridge's here. */
    p.button.click();
    await assert.rejects(again, /Disconnect was pressed/);
    assert.deepEqual(p.only('disconnect'), [['disconnect']]);
});

test('a press that connects is not taken as Disconnect', async () => {
    const p = page();
    document.addEventListener('click', () => { B.connect(p.handlers, { deviceId: ADDRESS }).catch(() => {}); });
    p.button.click();
    await tick();
    assert.equal(p.only('disconnect').length, 0);
    assert.equal(p.only('connect').length, 1);
});

test('the Remote codes go to the app when the list of X8s is saved', async () => {
    const p = page();
    localStorage.setItem('x8-devices', JSON.stringify({
        devices: [{ id: 1, name: 'Mine', code: '493817', bluetoothId: ADDRESS, bluetoothName: 'Portacapture X8' }, { id: 2, name: 'New', code: '111111', bluetoothId: null }],
        selected: 2
    }));
    assert.deepEqual(p.only('codes').at(-1)[1], { selected: '111111', byAddress: { [ADDRESS]: '493817' } });
    localStorage.setItem('something-else', '1');
    assert.equal(p.only('codes').length, 1);
});

test('after a wrong code the tab gets the connection a second later', async () => {
    const p = page();
    let link = null;
    B.connect(p.handlers, { deviceId: ADDRESS }).then((opened) => { link = opened; });
    await tick();
    p.set(ready(1, { lock: 'WRONG_CODE' }));
    await tick(900);
    assert.equal(link, null);
    await tick(400);
    assert.equal(link.id, ADDRESS);
});

test('a connection the tab has not asked for is attached with the Connect button', async () => {
    const stored = { devices: [{ id: 1, name: 'Mine', code: '', bluetoothId: ADDRESS }], selected: 1 };
    const p = page(idle, stored);
    p.set(ready());
    await tick(2700);
    assert.equal(p.button.clicks, 1);

    const q = page(idle, stored);
    q.button.textContent = 'Disconnect';
    q.set(ready());
    await tick(2700);
    assert.equal(q.button.clicks, 0);

    const other = page(idle, { devices: [{ id: 1, name: 'Other', code: '', bluetoothId: '11:22:33:44:55:66' }], selected: 1 });
    other.set(ready());
    await tick(2700);
    assert.equal(other.button.clicks, 0);
});

test('the tab ending a connection by itself leaves the app\'s connection up', async () => {
    const p = page(ready());
    const link = await B.connect(p.handlers, { deviceId: ADDRESS });
    /* As when the X8 does not answer the tab's status request in 2 s. */
    await link.disconnect();
    assert.deepEqual(p.events, ['disconnected']);
    assert.equal(p.only('disconnect').length, 0);
    await assert.rejects(link.send(B.batStatus()), /ended/);
    const again = await B.connect(p.handlers, { deviceId: ADDRESS, knownOnly: true });
    assert.equal(again.id, ADDRESS);
    assert.equal(p.only('connect').length, 0);
});

test('choosing another X8 in the list ends the app\'s connection', async () => {
    const p = page(ready());
    const link = await B.connect(p.handlers, { deviceId: ADDRESS });
    /* The tab ends the connection from the list's change event. */
    p.fire('change', () => link.disconnect());
    assert.deepEqual(p.only('disconnect'), [['disconnect']]);
});
