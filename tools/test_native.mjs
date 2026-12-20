/* Tests app/src/main/assets/page/x8_bt_native.js with a stub of the app (X8NativeHost):
   node --test tools/test_native.mjs
   The phone page's x8_bt.js is read from ../batchi-remote, or from the folder in CHIME_DIR. */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import path from 'node:path';

const here = import.meta.dirname;
const chime = process.env.CHIME_DIR || path.join(here, '..', '..', 'batchi-remote');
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
    const listeners = {};
    /* The tab's hooks (x8_bt_tab.js): its list of remembered X8s, and attach(). */
    let list = stored || { devices: [], selected: null };
    const changed = [];
    const tab = {
        attached: 0,
        attach: () => { tab.attached += 1; },
        devices: {
            list: () => list.devices.slice(),
            selected: () => list.devices.find((device) => device.id === list.selected) || null,
            onChange: (listener) => changed.push(listener)
        }
    };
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
        X8NativeHost: host, X8NativePage: undefined, X8BluetoothTab: tab,
        document: {
            hidden: false,
            addEventListener: (name, listener) => { (listeners[name] = listeners[name] || []).push(listener); },
            getElementById: () => null
        }
    });
    delete B.onUserDisconnect;
    vm.runInThisContext(nativeSource, { filename: 'x8_bt_native.js' });
    (listeners.DOMContentLoaded || []).forEach((listener) => listener());
    const P = globalThis.X8NativePage;
    const events = [];
    const handlers = { packet: (parsed) => events.push(parsed.type), disconnected: () => events.push('disconnected') };
    return {
        calls, events, handlers, tab, P,
        set: (next) => { state = next; P.state(next); },
        /* The page's list of X8s changes. */
        remember: (next) => { list = next; changed.forEach((listener) => listener()); },
        /* What the tab does when the user ends the connection (disconnect() in x8_bt_tab.js). */
        userDisconnect: (link) => { if (link) link.disconnect(); B.onUserDisconnect(); },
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
    p.userDisconnect(link);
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
    /* The tab has no connection to end here. */
    p.userDisconnect(null);
    await assert.rejects(again, /Disconnect was pressed/);
    assert.deepEqual(p.only('disconnect'), [['disconnect']]);
});

test('the Remote codes go to the app when the list of X8s changes', async () => {
    const p = page();
    const before = p.only('codes').length;
    p.remember({
        devices: [{ id: 1, name: 'Mine', code: '493817', bluetoothId: ADDRESS, bluetoothName: 'Portacapture X8' }, { id: 2, name: 'New', code: '111111', bluetoothId: null }],
        selected: 2
    });
    assert.equal(p.only('codes').length, before + 1);
    assert.deepEqual(p.only('codes').at(-1)[1], { selected: '111111', byAddress: { [ADDRESS]: '493817' } });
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

test('a connection the tab has not asked for is given to the tab', async () => {
    const stored = { devices: [{ id: 1, name: 'Mine', code: '', bluetoothId: ADDRESS }], selected: 1 };
    const p = page(idle, stored);
    p.set(ready());
    await tick(2700);
    assert.equal(p.tab.attached, 1);

    const other = page(idle, { devices: [{ id: 1, name: 'Other', code: '', bluetoothId: '11:22:33:44:55:66' }], selected: 1 });
    other.set(ready());
    await tick(2700);
    assert.equal(other.tab.attached, 0);

    /* The user ended it meanwhile. */
    const ended = page(idle, stored);
    ended.set(ready());
    ended.userDisconnect(null);
    await tick(2700);
    assert.equal(ended.tab.attached, 0);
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
    p.userDisconnect(link);
    assert.deepEqual(p.only('disconnect'), [['disconnect']]);
});
