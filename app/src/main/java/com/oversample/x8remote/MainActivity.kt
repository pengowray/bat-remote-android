package com.oversample.x8remote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import androidx.webkit.WebViewAssetLoader
import com.oversample.x8remote.link.LinkState
import org.json.JSONArray
import org.json.JSONObject

/** The phone page (batchi-chime) in a WebView. The page's Web Bluetooth is replaced by
    x8_bt_native.js, which talks to LinkHub through the `X8NativeHost` object below. */
class MainActivity : Activity(), LinkHub.Page {
    private lateinit var web: WebView
    private var loaded = false

    /* Packets for the page are sent in groups, one call into the page for each group. */
    private val packets = ArrayList<String>()
    private var packetsPosted = false

    /* What waits for the answer to a permission request. */
    private var afterBluetoothPermission: ((Boolean) -> Unit)? = null
    private var afterLocationPermission: ((Boolean) -> Unit)? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LinkHub.init(this)

        web = WebView(this)
        val root = FrameLayout(this)
        root.setBackgroundColor(getColor(R.color.page_background))
        root.addView(web, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        /* Android draws the app under the status bar and the navigation bar, and the
           keyboard covers the bottom: the page is kept between them. */
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }
        setContentView(root)

        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setGeolocationEnabled(true)
        /* The sound tabs play their chimes from a press, and keep playing in a chain. */
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.setBackgroundColor(getColor(R.color.page_background))
        web.addJavascriptInterface(Host(), "X8NativeHost")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                assets.shouldInterceptRequest(request.url)

            /* Only the bundled page is shown here. Any other address opens in the browser. */
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.host == ASSET_HOST) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (error: RuntimeException) {
                    /* No app opens this address. */
                }
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                loaded = true
            }

            /* Android ended the page's process, for memory or after a crash. The connection
               is LinkHub's and stays; the screen is made again with a new page, which
               attaches to it. */
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                LinkHub.log("The page's process ended" + if (detail.didCrash()) " with a crash" else "")
                loaded = false
                recreate()
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                withLocationPermission { granted -> callback.invoke(origin, granted, false) }
            }
        }

        /* Back goes through the page's own history first (the bar's jumps), then leaves the app.
           The connection is LinkHub's and is kept. */
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
            }
        }

        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) web.loadUrl(pageUrl(intent))
    }

    /* The page's address. The first start opens the X8 Bluetooth tab; after that the page
       opens the tab it was last on. A link from the X8's QR code (#x8 or #x8-493817, see
       setup.js) keeps its fragment, which the page reads and then removes. */
    private fun pageUrl(intent: Intent?): String {
        val settings = getPreferences(MODE_PRIVATE)
        val linked = intent?.data?.fragment?.takeIf { intent.action == Intent.ACTION_VIEW && it.matches(Regex("[A-Za-z0-9-]{1,20}")) }
        val fragment = linked ?: if (settings.getBoolean(FIRST_START, true)) "x8bt" else null
        settings.edit().putBoolean(FIRST_START, false).apply()
        return "https://$ASSET_HOST/page/index.html" + (fragment?.let { "#$it" } ?: "")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_VIEW && intent.data?.fragment != null) web.loadUrl(pageUrl(intent))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onStart() {
        super.onStart()
        LinkHub.page = this
        LinkHub.core.pageShown(true)
        if (loaded) call("shown", stateJson(LinkHub.state))
    }

    override fun onStop() {
        LinkHub.core.pageShown(false)
        super.onStop()
    }

    /* Android 12. Later versions use the callback registered in onCreate. */
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Android 12 calls this one")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
    }

    override fun onDestroy() {
        if (LinkHub.page === this) LinkHub.page = null
        web.destroy()
        super.onDestroy()
    }


    /* To the page. */

    private fun call(function: String, argument: String) {
        web.evaluateJavascript("window.X8NativePage&&X8NativePage.$function($argument)", null)
    }

    private fun stateJson(state: LinkState): String = JSONObject()
        .put("phase", state.phase.name)
        .put("lock", state.lock.name)
        .put("address", state.address ?: JSONObject.NULL)
        .put("name", LinkHub.deviceName)
        .put("epoch", state.epoch)
        .put("failure", state.failure ?: JSONObject.NULL)
        .toString()

    override fun state(state: LinkState) = call("state", stateJson(state))

    override fun packet(bytes: ByteArray) {
        packets += bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (packetsPosted) return
        packetsPosted = true
        web.postDelayed({
            packetsPosted = false
            val group = JSONArray(packets).toString()
            packets.clear()
            call("packets", group)
        }, PACKET_GROUP_MS)
    }

    /* From the page. The WebView calls these on a thread of its own. */

    private inner class Host {
        @JavascriptInterface
        fun adapterOn(): Boolean = LinkHub.bluetoothOn()

        @JavascriptInterface
        fun state(): String = stateJson(LinkHub.state)

        /** Connects to `address`. The answer is the state that follows. */
        @JavascriptInterface
        fun connect(address: String, name: String) = runOnUiThread {
            withBluetoothPermission { granted ->
                if (granted) LinkHub.connect(address, name)
                else call("refused", JSONObject.quote(getString(R.string.error_no_permission)))
            }
        }

        /** Shows the X8s nearby. Answered with X8NativePage.chosen, cancelled or refused. */
        @JavascriptInterface
        fun choose() = runOnUiThread {
            withBluetoothPermission { granted ->
                when {
                    !granted -> call("refused", JSONObject.quote(getString(R.string.error_no_permission)))
                    !LinkHub.bluetoothOn() -> call("refused", JSONObject.quote(getString(R.string.error_bluetooth_off)))
                    else -> showChooser()
                }
            }
        }

        /** Packets as hex, separated by commas, for one write. Answered with X8NativePage.sent. */
        @JavascriptInterface
        fun send(id: Int, hexPackets: String) = runOnUiThread {
            val list = try {
                hexPackets.split(",").map { hex -> hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
            } catch (error: NumberFormatException) {
                null
            }
            if (list == null) call("sent", "$id,${JSONObject.quote("Not hex.")}")
            else LinkHub.core.send(list) { error -> call("sent", "$id,${error?.let { JSONObject.quote(it) } ?: "null"}") }
        }

        @JavascriptInterface
        fun disconnect() = runOnUiThread { LinkHub.core.stop() }

        /** `{"selected": "493817" or null, "byAddress": {"AA:BB:...": "493817"}}` */
        @JavascriptInterface
        fun codes(json: String) = runOnUiThread {
            try {
                val value = JSONObject(json)
                val byAddress = value.optJSONObject("byAddress") ?: JSONObject()
                LinkHub.core.setCodes(
                    if (value.isNull("selected")) null else value.optString("selected"),
                    byAddress.keys().asSequence().associateWith { byAddress.optString(it) }
                )
            } catch (error: org.json.JSONException) {
                /* Not the page's list: the codes stay as they were. */
            }
        }

        @JavascriptInterface
        fun openLog() = runOnUiThread { startActivity(Intent(this@MainActivity, LogActivity::class.java)) }
    }

    /* Permissions. */

    private fun withBluetoothPermission(then: (Boolean) -> Unit) {
        if (LinkHub.hasBluetoothPermissions()) return then(true)
        afterBluetoothPermission = then
        /* The notification's permission is asked for with it, on Android 13 and later.
           Without it the connection is kept just the same; Android then lists the app
           under its active apps and shows no notification. */
        val wanted = LinkHub.BLUETOOTH_PERMISSIONS +
            (if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray())
        requestPermissions(wanted, REQUEST_BLUETOOTH)
    }

    private fun withLocationPermission(then: (Boolean) -> Unit) {
        if (LOCATION_PERMISSIONS.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) return then(true)
        afterLocationPermission = then
        requestPermissions(LOCATION_PERMISSIONS, REQUEST_LOCATION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_BLUETOOTH -> {
                val then = afterBluetoothPermission
                afterBluetoothPermission = null
                then?.invoke(LinkHub.hasBluetoothPermissions())
            }
            REQUEST_LOCATION -> {
                val then = afterLocationPermission
                afterLocationPermission = null
                then?.invoke(LOCATION_PERMISSIONS.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED })
            }
        }
    }

    /* The X8s nearby, as a list that fills while the phone scans. TASCAM's app picks the
       device by these two names; the serial port service is for an adapter with another name. */
    @SuppressLint("MissingPermission")
    private fun showChooser() {
        val scanner = getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
            ?: return call("refused", JSONObject.quote(getString(R.string.error_bluetooth_off)))
        class Found(val address: String, val name: String) {
            override fun toString() = getString(R.string.chooser_row, name, address)
        }
        val found = ArrayList<Found>()
        val adapter = ArrayAdapter<Found>(this, android.R.layout.simple_list_item_1, found)
        var answered = false
        val scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device.name ?: ""
                val hasService = result.scanRecord?.serviceUuids?.contains(ParcelUuid(AndroidRadio.SERVICE)) == true
                if (name !in X8_NAMES && !hasService) return
                if (found.any { it.address == result.device.address }) return
                found += Found(result.device.address, name.ifEmpty { getString(R.string.chooser_unnamed) })
                adapter.notifyDataSetChanged()
            }

            override fun onScanFailed(errorCode: Int) {
                LinkHub.log("The scan for X8s failed with code $errorCode")
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.chooser_title)
            .setAdapter(adapter) { _, which ->
                answered = true
                val picked = found[which]
                call("chosen", "${JSONObject.quote(picked.address)},${JSONObject.quote(picked.name)}")
            }
            .setNegativeButton(R.string.chooser_cancel, null)
            .setOnDismissListener {
                try {
                    scanner.stopScan(scan)
                } catch (error: RuntimeException) {
                    /* Bluetooth was turned off while the list was open. */
                }
                if (!answered) call("cancelled", "")
            }
            .create()
        /* Shown until the first X8 is found. */
        val searching = layoutInflater.inflate(android.R.layout.simple_list_item_1, null) as android.widget.TextView
        searching.setText(R.string.chooser_searching)
        dialog.listView.emptyView = searching
        dialog.show()
        (dialog.listView.parent as? ViewGroup)?.addView(searching)
        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan)
        } catch (error: RuntimeException) {
            LinkHub.log("The scan for X8s could not start: ${error.message}")
        }
    }

    private companion object {
        const val ASSET_HOST = "appassets.androidplatform.net"
        const val FIRST_START = "first-start"
        const val REQUEST_BLUETOOTH = 1
        const val REQUEST_LOCATION = 2
        const val PACKET_GROUP_MS = 30L
        val X8_NAMES = setOf("Portacapture X8", "Portacapture X6")
        val LOCATION_PERMISSIONS = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }
}
