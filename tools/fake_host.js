'use strict';

/* A stand-in for the Android app, for trying x8_bt_native.js with the real tab in a desktop
   browser (tools/preview.mjs serves the page with it). It is not in the APK.
   It does what the app's LinkCore does, in JavaScript: it connects with the page's own
   Web Bluetooth code, which with ?fake-x8 in the address runs against the page's fake X8
   (x8_bt_fake.js), unlocks with the Remote code, and connects again after a drop.
     FakeX8.drop()      loses the link (x8_bt_fake.js): the host reconnects 1.5 s later
     FakeHost.hide()    the page is hidden: no packets reach it
     FakeHost.show()    the page is shown again
     FakeHost.stop()    Disconnect, as from the notification
     FakeHost.calls     what the page asked of the host */
(function (root) {
    const B = root.X8Bluetooth;
    const webConnect = B.connect;
    const toHex = function (bytes) { return Array.from(bytes, function (b) { return b.toString(16).padStart(2, '0'); }).join(''); };
    const fromHex = function (hex) { return Uint8Array.from(hex.match(/../g).map(function (pair) { return parseInt(pair, 16); })); };
    const page = function (name) {
        const args = Array.prototype.slice.call(arguments, 1);
        root.setTimeout(function () { if (root.X8NativePage) root.X8NativePage[name].apply(null, args); }, 0);
    };

    let state = { phase: 'IDLE', lock: 'UNKNOWN', address: null, name: '', epoch: 0, failure: null };
    let link = null;
    let wanted = false;
    let shown = true;
    let codes = { selected: null, byAddress: {} };
    let lastUnlock = 0;
    let waiting = null;
    const calls = [];

    function set(change) {
        state = Object.assign({}, state, change);
        page('state', JSON.parse(JSON.stringify(state)));
    }

    function ask(packet, type) {
        return new Promise(function (resolve) {
            const timer = root.setTimeout(function () { waiting = null; resolve(null); }, 2000);
            waiting = function (parsed) {
                if (parsed.type !== type && parsed.type !== 'refused') return;
                root.clearTimeout(timer);
                waiting = null;
                resolve(parsed);
            };
            link.send(packet).catch(function () {});
        });
    }

    async function opened(open) {
        link = open;
        let lock = 'OPEN';
        const status = await ask(B.batStatus(), 'bat-status');
        if (status && status.type === 'bat-status' && status.locked) {
            const code = codes.byAddress[state.address] || codes.selected;
            if (!code) lock = 'NEEDS_CODE';
            else {
                lastUnlock = Math.max(Math.round(Date.now() / 1000), lastUnlock + 1);
                const reply = await ask(B.batUnlock(code, lastUnlock, -new Date().getTimezoneOffset()), 'bat-unlock');
                lock = reply && reply.result === B.UNLOCK.WRONG_CODE ? 'WRONG_CODE' : 'OPEN';
            }
        }
        if (link === open) set({ phase: 'READY', lock: lock, epoch: state.epoch + 1, failure: null });
    }

    const handlers = function () {
        const mine = {};
        mine.packet = function (parsed, bytes) {
            if (waiting) waiting(parsed);
            if (state.phase === 'READY' && shown) page('packets', [toHex(bytes)]);
        };
        mine.disconnected = function () {
            if (!wanted) return;
            link = null;
            set({ phase: 'RECONNECTING', lock: 'UNKNOWN' });
            root.setTimeout(function () {
                if (wanted) webConnect(handlers(), { deviceId: state.address, knownOnly: true }).then(opened, function () { mine.disconnected(); });
            }, 1500);
        };
        return mine;
    };

    root.X8NativeHost = {
        adapterOn: function () { return true; },
        state: function () { return JSON.stringify(state); },
        /* The browser's own chooser stands in for the app's list, and connects as it picks. */
        choose: function () {
            calls.push(['choose']);
            wanted = true;
            webConnect(handlers(), { deviceId: null }).then(function (open) {
                link = open;
                state = Object.assign({}, state, { address: open.id, name: open.name });
                page('chosen', open.id, open.name);
            }, function (error) {
                wanted = false;
                if (error.name === 'NotFoundError') page('cancelled');
                else page('refused', error.message);
            });
        },
        connect: function (address, name) {
            calls.push(['connect', address, name]);
            wanted = true;
            set({ phase: 'CONNECTING', address: address, name: name || state.name, failure: null });
            if (link) return void opened(link);
            webConnect(handlers(), { deviceId: address, knownOnly: true }).then(opened, function () {
                wanted = false;
                set({ phase: 'IDLE', address: null, failure: 'The X8 did not respond to 3 tries.' });
            });
        },
        send: function (id, packets) {
            calls.push(['send', id, packets]);
            if (!link) return page('sent', id, 'Not connected to the X8.');
            link.send(packets.split(',').map(fromHex)).then(function () { page('sent', id, null); }, function (error) { page('sent', id, error.message); });
        },
        disconnect: function () {
            calls.push(['disconnect']);
            wanted = false;
            const open = link;
            link = null;
            if (open) open.disconnect();
            set({ phase: 'IDLE', lock: 'UNKNOWN', address: null });
        },
        codes: function (json) { codes = JSON.parse(json); calls.push(['codes', codes]); },
        openLog: function () { calls.push(['openLog']); }
    };
    root.FakeHost = {
        calls: calls,
        hide: function () { shown = false; },
        show: function () { shown = true; page('shown', JSON.parse(JSON.stringify(state))); },
        stop: function () { root.X8NativeHost.disconnect(); }
    };
}(window));
