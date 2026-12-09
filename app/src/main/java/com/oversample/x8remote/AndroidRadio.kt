package com.oversample.x8remote

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import com.oversample.x8remote.link.LinkCore
import com.oversample.x8remote.link.Radio
import java.util.UUID

/** The X8's adapter (TASCAM AK-BT1) through Android's Bluetooth LE. Every call and every
    callback is on `handler`'s thread. The permissions are checked before LinkHub.connect. */
@SuppressLint("MissingPermission")
class AndroidRadio(
    private val context: Context,
    private val handler: Handler,
    private val log: (String) -> Unit,
) : Radio {
    lateinit var core: LinkCore

    private var gatt: BluetoothGatt? = null
    private var fifo: BluetoothGattCharacteristic? = null
    private var credits: BluetoothGattCharacteristic? = null

    /* Goes up whenever a connection or a try is ended, so that a late callback of an
       ended one is ignored. */
    private var generation = 0

    override fun connect(address: String, auto: Boolean) {
        close()
        val mine = generation
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                ?: return failLater(mine, "this phone has no Bluetooth")
            val device = adapter.getRemoteDevice(address)
            gatt = device.connectGatt(context, auto, Callback(mine), BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler)
            if (gatt == null) failLater(mine, "Android gave no connection")
        } catch (error: SecurityException) {
            failLater(mine, "the Bluetooth permission is missing")
        } catch (error: IllegalArgumentException) {
            failLater(mine, "$address is not a Bluetooth address")
        }
    }

    private fun failLater(mine: Int, reason: String) {
        handler.post { if (mine == generation) down(reason) }
    }

    override fun close() {
        generation += 1
        val old = gatt ?: return
        gatt = null
        fifo = null
        credits = null
        try {
            old.disconnect()
            old.close()
        } catch (error: SecurityException) {
            /* The permission was taken away: the connection is gone with it. */
        }
    }

    private fun down(reason: String) {
        close()
        core.radioDown(reason)
    }

    override fun write(toCredits: Boolean, bytes: ByteArray) {
        val mine = generation
        val characteristic = if (toCredits) credits else fifo
        val open = gatt
        var started = false
        if (open != null && characteristic != null) {
            try {
                started = if (Build.VERSION.SDK_INT >= 33) {
                    open.writeCharacteristic(characteristic, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        characteristic.value = bytes
                        open.writeCharacteristic(characteristic)
                    }
                }
            } catch (error: SecurityException) {
                started = false
            }
        }
        if (!started) handler.post { if (mine == generation) core.writeDone(false) }
    }

    private inner class Callback(private val mine: Int) : BluetoothGattCallback() {
        /* Credits first, then FIFO: the order TASCAM's app turns the notifications on. */
        private var toEnable = ArrayDeque<BluetoothGattCharacteristic>()

        private val current get() = mine == generation

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (!current) return
            LinkHub.keepAwake()
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                /* The 13 start-up requests are one write of 221 bytes. A larger packet
                   size lets it go as one packet; without it Android splits the write
                   itself (a "long write"), which the adapter may or may not take. */
                if (!g.requestMtu(MTU)) g.discoverServices()
            } else {
                down(if (newState == BluetoothProfile.STATE_CONNECTED) "Bluetooth status $status" else "disconnected (Bluetooth status $status)")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (!current) return
            log("Packet size (MTU) $mtu" + if (status == BluetoothGatt.GATT_SUCCESS) "" else ", request refused with status $status")
            if (!g.discoverServices()) down("could not look for the serial port service")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (!current) return
            val service = g.getService(SERVICE)
            val f = service?.getCharacteristic(FIFO)
            val c = service?.getCharacteristic(CREDITS)
            if (status != BluetoothGatt.GATT_SUCCESS || f == null || c == null) {
                return down("this device has no X8 serial port service")
            }
            fifo = f
            credits = c
            toEnable = ArrayDeque(listOf(c, f))
            enableNext(g)
        }

        private fun enableNext(g: BluetoothGatt) {
            val characteristic = toEnable.removeFirstOrNull() ?: return core.radioUp()
            val descriptor = characteristic.getDescriptor(CLIENT_CONFIG)
            if (descriptor == null || !g.setCharacteristicNotification(characteristic, true)) {
                return down("could not turn on the X8's notifications")
            }
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(descriptor)
                }
            }
            if (!started) down("could not turn on the X8's notifications")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (!current) return
            if (status != BluetoothGatt.GATT_SUCCESS) return down("the X8 refused its notifications (status $status)")
            enableNext(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (!current) return
            if (status != BluetoothGatt.GATT_SUCCESS) log("A write of ${if (characteristic.uuid == CREDITS) "credits" else "packets"} failed with status $status")
            core.writeDone(status == BluetoothGatt.GATT_SUCCESS)
        }

        /* Android 13 and later. */
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (current) notified(characteristic.uuid, value)
        }

        /* Android 12. */
        @Deprecated("Android 12 calls this one")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            if (current) notified(characteristic.uuid, value.copyOf())
        }

        private fun notified(uuid: UUID, value: ByteArray) {
            if (uuid == FIFO) core.notifiedFifo(value) else if (uuid == CREDITS) core.notifiedCredits(value)
        }
    }

    companion object {
        /* u-blox serial port service: https://github.com/u-blox/sps */
        val SERVICE: UUID = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d701")
        val FIFO: UUID = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d703")
        val CREDITS: UUID = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d704")
        val CLIENT_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val MTU = 247
    }
}
