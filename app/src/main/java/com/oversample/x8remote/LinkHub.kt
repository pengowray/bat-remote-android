package com.oversample.x8remote

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import com.oversample.x8remote.link.Clock
import com.oversample.x8remote.link.LinkCore
import com.oversample.x8remote.link.LinkEvents
import com.oversample.x8remote.link.LinkState
import com.oversample.x8remote.link.Phase
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** The one connection to an X8, for the whole app. It belongs to no screen: the page
    (MainActivity) and the notification (LinkService) both show its state, and it goes on
    while neither is on screen. Everything here runs on the main thread. */
@SuppressLint("StaticFieldLeak") /* The application's context, which lives as long as the app. */
object LinkHub {
    interface Page {
        fun state(state: LinkState)
        fun packet(bytes: ByteArray)
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private lateinit var radio: AndroidRadio
    private var wakeLock: PowerManager.WakeLock? = null
    private val logLines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    lateinit var core: LinkCore
        private set
    var page: Page? = null

    /** The name the connected device gave when it was chosen, for the notification. */
    var deviceName: String = ""
        private set

    val state: LinkState get() = core.state
    val log: List<String> get() = logLines.toList()

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        radio = AndroidRadio(app, handler, ::log)
        core = LinkCore(radio, object : Clock {
            override fun wallMs() = System.currentTimeMillis()
            override fun utcOffsetMinutes() = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000
            override fun after(ms: Long, run: () -> Unit): () -> Unit {
                val task = Runnable { run() }
                handler.postDelayed(task, ms)
                return { handler.removeCallbacks(task) }
            }
        }, object : LinkEvents {
            override fun state(state: LinkState) = stateChanged(state)
            override fun packet(bytes: ByteArray) { page?.packet(bytes) }
            override fun log(line: String) = this@LinkHub.log(line)
        })
        radio.core = core
        wakeLock = app.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "x8remote:connecting")
            ?.apply { setReferenceCounted(false) }
        core.bluetooth(bluetoothOn())
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> core.bluetooth(true)
                    BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> core.bluetooth(false)
                }
            }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    fun bluetoothOn(): Boolean =
        app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    fun hasBluetoothPermissions(): Boolean = BLUETOOTH_PERMISSIONS.all {
        app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    /** A press of Connect, with the app on screen and the Bluetooth permissions given. */
    fun connect(address: String, name: String) {
        deviceName = name
        log("Connect to ${name.ifEmpty { "X8" }} ($address)")
        core.bluetooth(bluetoothOn())
        core.start(address)
    }

    fun log(line: String) {
        /* Also in the phone's system log, for `adb logcat -s BatRemote`. */
        android.util.Log.i("BatRemote", line)
        logLines.addLast("${stamp.format(Date())}  $line")
        while (logLines.size > LOG_LINES) logLines.removeFirst()
    }

    /** Keeps the phone's processor running for a while: called when a connection drops or
        is made with the screen off, so that the tries that follow and the unlock run. While
        connected nothing is held; the radio wakes the phone for each packet. */
    fun keepAwake() {
        if (state.phase == Phase.CONNECTING || state.phase == Phase.RECONNECTING) wakeLock?.acquire(AWAKE_MS)
    }

    private fun stateChanged(state: LinkState) {
        log("State: ${state.phase}" + (if (state.phase == Phase.READY) ", lock ${state.lock}, recorder ${state.recorder}" else "") +
            (state.failure?.let { ", $it" } ?: ""))
        when (state.phase) {
            Phase.CONNECTING, Phase.RECONNECTING -> wakeLock?.acquire(AWAKE_MS)
            else -> if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        LinkService.show(app, state)
        page?.state(state)
    }

    val BLUETOOTH_PERMISSIONS = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    private const val LOG_LINES = 500

    /* Three tries of 15 s with their gaps, and the unlock. */
    private const val AWAKE_MS = 60_000L
}
