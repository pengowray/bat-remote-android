'use strict';

/* The phone page inside the Android app. This file replaces the page's Web Bluetooth
   (X8Bluetooth.connect, supported and available in x8_bt.js) with the app's own
   connection, which the app keeps while the page is hidden and the screen is off.
   The build puts its script tag into index.html after x8_bt_tab.js and before setup.js.
   In a browser there is no X8NativeHost and this file does nothing.

   The app (LinkHub and LinkCore, in Kotlin) connects, keeps the serial port service's
   credits, unlocks with the Remote code after each connect, and connects again after a
   drop until Disconnect. The page's tab (x8_bt_tab.js) is unchanged, so this file fits
   the app's connection to what the tab expects of X8Bluetooth.connect:

   - connect() ends with { send, disconnect, name, id, chosen } once the app's connection
     is READY. `id` is the X8's Bluetooth address.
   - A drop is reported with handlers.disconnected(). The tab then calls connect() again
     with options.knownOnly, and that call waits for the app's own reconnect, however long
     it takes. The tab shows "reconnecting" for as long.
   - While the page is hidden the app sends it no packets. When the page is shown again on
     the same connection, the start-up requests are sent again, which brings every value
     on the page up to date. If the connection was replaced meanwhile, the tab is told of
     a drop and attaches to the new connection.

   The tab has three hooks for this file (x8_bt_tab.js, "For a host that keeps the
   connection itself"); the build fails if the page's copy lacks one of them:
   - X8Bluetooth.onUserDisconnect is called when the user ends the connection or the
     tries to get it back: with Disconnect, or by choosing another X8. Only that ends the
     app's connection. The tab also ends a connection by itself when the X8 is slow to
     answer; that only detaches the tab.
   - X8BluetoothTab.attach() has the tab take a connection the app already holds.
   - X8BluetoothTab.devices is the list of remembered X8s, with their Remote codes.

   The app calls X8NativePage.state, packets, sent, chosen, cancelled, refused and shown.
   tools/test_native.mjs tests this file with a fake X8NativeHost. */
(function (root) {
    const host = root.X8NativeHost;
    const B = root.X8Bluetooth;
    if (!host || !B) return;

    /* The X8 answers no unlock for 1 s after a wrong code (bat firmware B311). The app has
       just sent one when its state is WRONG_CODE, and the tab sends the code again as soon
       as it has the connection. */
    const AFTER_WRONG_CODE_MS = 1100;
    /* How long a connection of the app's with no tab attached waits for the tab to ask
       for it, before this file has the tab take it. The tab asks by itself 1.5 s after a
       drop. */
    const ATTACH_AFTER_MS = 2500;

    const delay = function (ms) { return new Promise(function (resolve) { root.setTimeout(resolve, ms); }); };
    const named = function (name, message) { return Object.assign(new Error(message), { name: name }); };
    const toHex = function (bytes) { return Array.from(bytes, function (b) { return b.toString(16).padStart(2, '0'); }).join(''); };
    const fromHex = function (hex) {
        const bytes = new Uint8Array(hex.length / 2);
        for (let i = 0; i < bytes.length; i += 1) bytes[i] = parseInt(hex.substr(i * 2, 2), 16);
        return bytes;
    };
    const sameAddress = function (a, b) { return Boolean(a) && Boolean(b) && a.toUpperCase() === b.toUpperCase(); };

    let state = JSON.parse(host.state());
    /* The tab's connection: { handlers, epoch }, or null. */
    let attached = null;
    /* A connect() that has not ended: { resolve, reject, chosen }, or null. */
    let pending = null;
    /* A chooser that is open: { resolve, reject }, or null. */
    let choosing = null;
    let nextSend = 1;
    const sends = new Map();
    let attachTimer = null;

    /* The page's list of remembered X8s (x8_devices.js), or null before the tab is set up. */
    const remembered = function () { return root.X8BluetoothTab && root.X8BluetoothTab.devices ? root.X8BluetoothTab.devices : null; };

    /* The Remote codes go to the app, which unlocks with them when it reconnects while
       the page is hidden. */
    function pushCodes() {
        const devices = remembered();
        if (!devices) return;
        const selected = devices.selected();
        const byAddress = {};
        devices.list().forEach(function (device) {
            if (typeof device.bluetoothId === 'string' && typeof device.code === 'string' && device.code !== '') byAddress[device.bluetoothId] = device.code;
        });
        host.codes(JSON.stringify({ selected: selected && typeof selected.code === 'string' && selected.code !== '' ? selected.code : null, byAddress: byAddress }));
    }

    /* The Bluetooth address of the X8 selected in the page's list, or null. */
    function selectedAddress() {
        const devices = remembered();
        const selected = devices ? devices.selected() : null;
        return selected && selected.bluetoothId ? selected.bluetoothId : null;
    }

    function send(mine, packets) {
        if (attached !== mine) return Promise.reject(new Error('The connection to the X8 ended.'));
        const list = packets.length > 0 && typeof packets[0] === 'number' ? [packets] : Array.from(packets);
        if (list.some(B.forbidden)) return Promise.reject(new Error('Upload and firmware update packets are never sent.'));
        return new Promise(function (resolve, reject) {
            const id = nextSend;
            nextSend += 1;
            sends.set(id, { resolve: resolve, reject: reject });
            host.send(id, list.map(toHex).join(','));
        });
    }

    /* Gives the tab the app's connection, which is READY. */
    function attach(handlers, chosen) {
        const mine = { handlers: handlers, epoch: state.epoch };
        attached = mine;
        return {
            send: function (packets) { return send(mine, packets); },
            /* Detaches the tab; the app's connection and its reconnecting go on. The tab calls
               this by itself when a status request gets no answer in 2 s (openLink in
               x8_bt_tab.js); in a browser that drops one try. When the user ends the
               connection, the tab calls B.onUserDisconnect as well, straight after this. */
            disconnect: function () {
                if (attached !== mine) return Promise.resolve();
                attached = null;
                attachLater();
                if (handlers.disconnected) handlers.disconnected();
                return Promise.resolve();
            },
            name: state.name || '', id: state.address || '', chosen: chosen
        };
    }

    function waitForReady(handlers, chosen) {
        if (pending) pending.reject(new Error('Another connection was asked for.'));
        return new Promise(function (resolve, reject) {
            pending = { resolve: resolve, reject: reject };
        }).then(function () {
            /* state is READY here. */
            const wait = state.lock === 'WRONG_CODE' ? delay(AFTER_WRONG_CODE_MS) : Promise.resolve();
            return wait.then(function () {
                if (state.phase !== 'READY') throw named('NetworkError', 'The connection to the X8 ended.');
                return attach(handlers, chosen);
            });
        });
    }

    function choose() {
        return new Promise(function (resolve, reject) {
            choosing = { resolve: resolve, reject: reject };
            host.choose();
        }).finally(function () { choosing = null; });
    }

    const busy = function () { return state.phase === 'CONNECTING' || state.phase === 'RECONNECTING' || state.phase === 'BLUETOOTH_OFF'; };

    async function connect(handlers, options) {
        root.clearTimeout(attachTimer);
        pushCodes();
        const address = options && options.deviceId ? options.deviceId : null;
        if (attached) attached = null;

        if (options && options.knownOnly) {
            /* The tab's own try after a drop. The app is already trying; a connection
               that Disconnect ended (also from the notification) is not started again. */
            if (!sameAddress(address, state.address)) throw named('NetworkError', 'The X8 did not answer');
            if (state.phase === 'READY') return attach(handlers, false);
            if (busy()) return waitForReady(handlers, false);
            throw named('NetworkError', 'The X8 did not answer');
        }

        /* A press of Connect to X8. The app may hold this X8's connection already: after
           the page was loaded again, or with the tab attached by this file. */
        if ((state.phase === 'READY' || busy()) && (address === null || sameAddress(address, state.address))) {
            return state.phase === 'READY' ? attach(handlers, false) : waitForReady(handlers, false);
        }
        if (address !== null) {
            const ready = waitForReady(handlers, false);
            host.connect(address, '');
            return ready;
        }
        const picked = await choose();
        const ready = waitForReady(handlers, true);
        host.connect(picked.address, picked.name);
        return ready;
    }

    function onState(next) {
        const before = state;
        state = next;
        if (pending) {
            const waiting = pending;
            if (state.phase === 'READY') {
                pending = null;
                waiting.resolve();
            } else if (state.phase === 'IDLE') {
                pending = null;
                /* After a SecurityError for a remembered X8, the tab's next press offers the list of X8s. */
                waiting.reject(named('SecurityError', state.failure || 'The X8 did not answer.'));
            }
            return;
        }
        if (attached && (state.phase !== 'READY' || state.epoch !== attached.epoch)) {
            const was = attached;
            attached = null;
            sends.forEach(function (waiting) { waiting.reject(new Error('The connection to the X8 ended.')); });
            sends.clear();
            if (was.handlers.disconnected) was.handlers.disconnected();
        }
        if (!attached && state.phase === 'READY' && (before.phase !== 'READY' || before.epoch !== state.epoch)) attachLater();
    }

    /* The app has a connection and the tab has not asked for it: after the page was loaded
       again, or when the tab had stopped trying. The tab takes it as a press of Connect to
       X8 would, unless it has or is getting a connection (X8BluetoothTab.attach). */
    function attachLater() {
        root.clearTimeout(attachTimer);
        attachTimer = root.setTimeout(function () {
            const tab = root.X8BluetoothTab;
            if (attached || pending || choosing || state.phase !== 'READY' || root.document.hidden || !tab || !tab.attach) return;
            const selected = selectedAddress();
            if (selected !== null && !sameAddress(selected, state.address)) return;
            tab.attach();
        }, ATTACH_AFTER_MS);
    }

    root.X8NativePage = {
        state: onState,
        packets: function (list) {
            const mine = attached;
            if (!mine || !mine.handlers.packet) return;
            list.forEach(function (hex) {
                const bytes = fromHex(hex);
                const parsed = B.parse(bytes);
                if (parsed && attached === mine) mine.handlers.packet(parsed, bytes);
            });
        },
        sent: function (id, error) {
            const waiting = sends.get(id);
            if (!waiting) return;
            sends.delete(id);
            if (error === null) waiting.resolve();
            else waiting.reject(new Error(error));
        },
        chosen: function (address, name) { if (choosing) choosing.resolve({ address: address, name: name }); },
        /* The list of X8s was closed without a choice: not a failure, as with the browser's chooser. */
        cancelled: function () { if (choosing) choosing.reject(named('NotFoundError', 'No X8 was chosen.')); },
        refused: function (message) {
            if (choosing) choosing.reject(new Error(message));
            else if (pending) {
                const waiting = pending;
                pending = null;
                waiting.reject(new Error(message));
            }
        },
        /* The page is on screen again. */
        shown: function (now) {
            const mine = attached;
            const sameConnection = mine && now.phase === 'READY' && now.epoch === mine.epoch;
            onState(now);
            if (sameConnection && attached === mine) send(mine, B.startUpRequests()).catch(function () {});
        }
    };

    B.supported = function () { return true; };
    B.available = function () { return Promise.resolve(Boolean(host.adapterOn())); };
    B.connect = connect;

    /* The user ended the connection, or the tries to get it back. */
    B.onUserDisconnect = function () {
        root.clearTimeout(attachTimer);
        if (pending) {
            const waiting = pending;
            pending = null;
            waiting.reject(new Error('Disconnect was pressed.'));
        }
        if (state.phase !== 'IDLE') host.disconnect();
    };

    root.document.addEventListener('DOMContentLoaded', function () {
        /* setup.js has set the tab up by now. */
        const devices = remembered();
        if (devices) devices.onChange(pushCodes);
        pushCodes();
        const panel = root.document.getElementById('panel-x8bt');
        if (panel) {
            const line = root.document.createElement('p');
            /* Rarely used, so a link like the ones above it and not a button. */
            const link = root.document.createElement('a');
            link.href = '#';
            link.textContent = 'Connection log';
            link.addEventListener('click', function (event) { event.preventDefault(); host.openLog(); });
            line.append(link);
            panel.append(line);
        }
        if (state.phase === 'READY') attachLater();
    });
}(typeof window === 'undefined' ? globalThis : window));
