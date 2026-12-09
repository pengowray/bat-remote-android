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

   The tab's Disconnect button does not call anything while a reconnect is under way (the
   tab has no connection to end), so a press of #bt-connect that neither calls connect()
   nor ends a connection is taken as Disconnect.

   The tab ends a connection by itself when the X8 is slow to answer. That must not end the
   app's connection, so the connection's disconnect() reaches the app only while the page
   is handling something the user did.

   The app calls X8NativePage.state, packets, sent, chosen, cancelled, refused and shown.
   tools/test_native.mjs tests this file with a fake X8NativeHost. */
(function (root) {
    const host = root.X8NativeHost;
    const B = root.X8Bluetooth;
    if (!host || !B) return;

    const STORAGE_KEY = 'x8-devices';
    /* The X8 answers no unlock for 1 s after a wrong code (bat firmware B311). The app has
       just sent one when its state is WRONG_CODE, and the tab sends the code again as soon
       as it has the connection. */
    const AFTER_WRONG_CODE_MS = 1100;
    /* How long a connection of the app's with no tab attached waits for the tab to ask
       for it, before this file presses the tab's Connect button. The tab asks by itself
       1.5 s after a drop. */
    const ATTACH_AFTER_MS = 2500;
    const CONNECT_LABEL = 'Connect to X8';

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
    let connectCalls = 0;
    let nextSend = 1;
    const sends = new Map();
    let attachTimer = null;
    /* True while a press, a choice or a key of the user's is being handled by the page. */
    let userActing = false;

    /* The Remote codes, read from the page's remembered X8s (x8_devices.js): the app
       unlocks with them when it reconnects while the page is hidden. */
    function pushCodes() {
        let stored = null;
        try {
            stored = JSON.parse(root.localStorage.getItem(STORAGE_KEY));
        } catch (error) {
            /* No storage, or not the list. */
        }
        const devices = stored && Array.isArray(stored.devices) ? stored.devices : [];
        const selected = devices.find(function (device) { return device && device.id === stored.selected; });
        const byAddress = {};
        devices.forEach(function (device) {
            if (device && typeof device.bluetoothId === 'string' && typeof device.code === 'string' && device.code !== '') byAddress[device.bluetoothId] = device.code;
        });
        host.codes(JSON.stringify({ selected: selected && typeof selected.code === 'string' && selected.code !== '' ? selected.code : null, byAddress: byAddress }));
    }

    /* The Bluetooth address of the X8 selected in the page's list, or null. */
    function selectedAddress() {
        try {
            const stored = JSON.parse(root.localStorage.getItem(STORAGE_KEY));
            const selected = stored.devices.find(function (device) { return device.id === stored.selected; });
            return selected && selected.bluetoothId ? selected.bluetoothId : null;
        } catch (error) {
            return null;
        }
    }

    try {
        const setItem = root.Storage.prototype.setItem;
        root.Storage.prototype.setItem = function (key) {
            setItem.apply(this, arguments);
            if (key === STORAGE_KEY) pushCodes();
        };
    } catch (error) {
        /* The codes are still sent at each connect. */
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
            /* Only the user ends the app's connection: with Disconnect, or by choosing another
               X8 in the list. The tab also calls this by itself, when a status request gets no
               answer in 2 s (openLink in x8_bt_tab.js); in a browser that drops one try. Here it
               only detaches the tab, and the app's connection and its reconnecting go on. */
            disconnect: function () {
                if (attached !== mine) return Promise.resolve();
                attached = null;
                if (userActing) host.disconnect();
                else attachLater();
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
        connectCalls += 1;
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
       again, or when the tab had stopped trying. The tab's own Connect button attaches it. */
    function attachLater() {
        root.clearTimeout(attachTimer);
        attachTimer = root.setTimeout(function () {
            const button = root.document.getElementById('bt-connect');
            if (attached || pending || choosing || state.phase !== 'READY' || root.document.hidden || !button) return;
            const selected = selectedAddress();
            if (selected !== null && !sameAddress(selected, state.address)) return;
            /* The same button is Disconnect while the tab has or awaits a connection: it is
               pressed only under the tab's label for connecting (TEXT.connect in x8_bt_tab.js). */
            if (button.textContent.trim() !== CONNECT_LABEL) return;
            button.click();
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

    ['click', 'change', 'input', 'keydown'].forEach(function (name) {
        root.document.addEventListener(name, function () {
            userActing = true;
            root.setTimeout(function () { userActing = false; }, 0);
        }, true);
    });

    root.document.addEventListener('click', function (event) {
        const button = event.target && event.target.closest ? event.target.closest('#bt-connect') : null;
        if (!button) return;
        const calls = connectCalls;
        const hadConnection = attached !== null;
        root.setTimeout(function () {
            if (calls !== connectCalls || hadConnection) return;
            /* Disconnect, pressed while the tab was waiting to reconnect. */
            if (pending) {
                const waiting = pending;
                pending = null;
                waiting.reject(new Error('Disconnect was pressed.'));
            }
            if (state.phase !== 'IDLE') host.disconnect();
        }, 0);
    }, true);

    root.document.addEventListener('DOMContentLoaded', function () {
        pushCodes();
        const panel = root.document.getElementById('panel-x8bt');
        if (panel) {
            const line = root.document.createElement('p');
            const button = root.document.createElement('button');
            button.type = 'button';
            button.className = 'link-button';
            button.textContent = 'Connection log';
            button.addEventListener('click', function () { host.openLog(); });
            line.append(button);
            panel.append(line);
        }
        if (state.phase === 'READY') attachLater();
    });
}(typeof window === 'undefined' ? globalThis : window));
