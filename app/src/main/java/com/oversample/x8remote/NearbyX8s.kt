package com.oversample.x8remote

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView

/** The X8s nearby, as a list that fills while the phone scans. TASCAM's app picks the
    device by the two names below; the serial port service is for an adapter with another
    name. The caller has the Bluetooth permissions and Bluetooth is on. */
object NearbyX8s {
    private val NAMES = setOf("Portacapture X8", "Portacapture X6")

    /** Exactly one of `chosen`, `cancelled` (the list was closed) and `unavailable` (the
        phone has no scanner now) is called. */
    @SuppressLint("MissingPermission")
    fun show(activity: Activity, chosen: (address: String, name: String) -> Unit, cancelled: () -> Unit, unavailable: () -> Unit) {
        val scanner = activity.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
            ?: return unavailable()
        class Found(val address: String, val name: String) {
            override fun toString() = activity.getString(R.string.chooser_row, name, address)
        }
        val found = ArrayList<Found>()
        val adapter = ArrayAdapter<Found>(activity, android.R.layout.simple_list_item_1, found)
        var answered = false
        val scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device.name ?: ""
                val hasService = result.scanRecord?.serviceUuids?.contains(ParcelUuid(AndroidRadio.SERVICE)) == true
                if (name !in NAMES && !hasService) return
                if (found.any { it.address == result.device.address }) return
                found += Found(result.device.address, name.ifEmpty { activity.getString(R.string.chooser_unnamed) })
                adapter.notifyDataSetChanged()
            }

            override fun onScanFailed(errorCode: Int) {
                LinkHub.log("The scan for X8s failed with code $errorCode")
            }
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.chooser_title)
            .setAdapter(adapter) { _, which ->
                answered = true
                chosen(found[which].address, found[which].name)
            }
            .setNegativeButton(R.string.chooser_cancel, null)
            .setOnDismissListener {
                try {
                    scanner.stopScan(scan)
                } catch (error: RuntimeException) {
                    /* Bluetooth was turned off while the list was open. */
                }
                if (!answered) cancelled()
            }
            .create()
        /* Shown until the first X8 is found. */
        val searching = activity.layoutInflater.inflate(android.R.layout.simple_list_item_1, null) as TextView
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
}
