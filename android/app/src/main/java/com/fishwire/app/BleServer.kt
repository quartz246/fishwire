package com.fishwire.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/** Bluetooth LE peripheral role: advertises the Fishwire service, accepts writes on RX, notifies frames on TX.
 *  Same frames as BleLink. One notification in flight per device (onNotificationSent releases the next piece). */
@SuppressLint("MissingPermission")
class BleServer(private val ctx: Context, val name: String, private val log: (String) -> Unit = {}) {
    var onPeers: (List<String>) -> Unit = {}
    var onData: (ByteArray, String) -> Unit = { _, _ -> }
    private val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private var server: BluetoothGattServer? = null
    private var tx: BluetoothGattCharacteristic? = null
    @Volatile private var running = false

    private class In(val dev: BluetoothDevice) {
        @Volatile var name: String? = null
        @Volatile var subscribed = false
        var mtu = 23
        val inbuf = ByteArrayOutputStream()
        val queue = ArrayDeque<ByteArray>()
        var sending = false
    }
    private val ins = ConcurrentHashMap<String, In>()
    val readyNames: List<String> get() = ins.values.filter { it.subscribed }.mapNotNull { it.name }.distinct().sorted()

    private val adv = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings) { log("ble advertising as $name") }
        override fun onStartFailure(e: Int) { log("ble advertising FAILED code=$e") }
    }

    fun start() {
        if (running) return
        val a = mgr?.adapter ?: run { log("ble server: no Bluetooth"); return }
        if (!BleLink.allowed(ctx) || !a.isEnabled) { log("ble server: not allowed or Bluetooth off"); return }
        val advertiser = a.bluetoothLeAdvertiser ?: run { log("ble server: this phone cannot advertise"); return }
        val srv = mgr.openGattServer(ctx, cb) ?: run { log("ble server: could not open"); return }
        val svc = BluetoothGattService(BleLink.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(BleLink.RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE)
        val t = BluetoothGattCharacteristic(BleLink.TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        t.addDescriptor(BluetoothGattDescriptor(BleLink.CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        svc.addCharacteristic(rx); svc.addCharacteristic(t)
        srv.addService(svc)
        server = srv; tx = t; running = true
        advertiser.startAdvertising(
            AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).setConnectable(true).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(BleLink.SERVICE)).setIncludeDeviceName(false).build(), adv)
    }

    fun stop() {
        if (!running) return
        running = false
        try { mgr?.adapter?.bluetoothLeAdvertiser?.stopAdvertising(adv) } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        server = null; ins.clear()
    }

    private val cb = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) { ins[d.address] = In(d); log("ble connected (as peripheral) from=${d.address}") }
            else if (newState == BluetoothProfile.STATE_DISCONNECTED) { val i = ins.remove(d.address); log("ble disconnected (as peripheral) ${i?.name ?: d.address}"); onPeers(readyNames) }
        }
        override fun onMtuChanged(d: BluetoothDevice, mtu: Int) { ins[d.address]?.mtu = mtu }
        override fun onDescriptorWriteRequest(d: BluetoothDevice, reqId: Int, desc: BluetoothGattDescriptor, prepared: Boolean, needsResp: Boolean, offset: Int, value: ByteArray) {
            if (needsResp) server?.sendResponse(d, reqId, BluetoothGatt.GATT_SUCCESS, 0, null)
            val i = ins.getOrPut(d.address) { In(d) }
            i.subscribed = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            if (i.subscribed) { log("ble subscribed (as peripheral)"); notify(i, byteArrayOf(1) + name.toByteArray()) }
        }
        override fun onCharacteristicWriteRequest(d: BluetoothDevice, reqId: Int, ch: BluetoothGattCharacteristic, prepared: Boolean, needsResp: Boolean, offset: Int, value: ByteArray) {
            if (needsResp) server?.sendResponse(d, reqId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (ch.uuid != BleLink.RX) return
            val i = ins.getOrPut(d.address) { In(d) }
            val fs = synchronized(i) { i.inbuf.write(value); BleLink.frames(i.inbuf) }
            for (f in fs) {
                if (f[0].toInt() == 1) { i.name = String(f, 1, f.size - 1); log("ble peer named ${i.name} (we are peripheral)"); onPeers(readyNames) }
                else i.name?.let { onData(f, it) }
            }
        }
        override fun onNotificationSent(d: BluetoothDevice, status: Int) {
            val i = ins[d.address] ?: return
            synchronized(i) { i.sending = false }
            pump(i)
        }
    }

    private fun notify(i: In, payload: ByteArray) {
        val all = BleLink.framed(payload); val step = maxOf(20, i.mtu - 3)
        synchronized(i) { var k = 0; while (k < all.size) { i.queue.addLast(all.copyOfRange(k, minOf(all.size, k + step))); k += step } }
        pump(i)
    }

    private fun pump(i: In) {
        val s = server ?: return; val t = tx ?: return
        val piece = synchronized(i) { if (i.sending || i.queue.isEmpty()) return; i.sending = true; i.queue.removeFirst() }
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) s.notifyCharacteristicChanged(i.dev, t, false, piece) == 0
            else { @Suppress("DEPRECATION") t.value = piece; @Suppress("DEPRECATION") s.notifyCharacteristicChanged(i.dev, t, false) }
        } catch (_: Exception) { false }
        if (!ok) { synchronized(i) { i.sending = false; i.queue.clear() }; log("ble notify failed") }
    }

    fun send(data: ByteArray, except: String? = null) {
        for (i in ins.values) { val n = i.name ?: continue; if (i.subscribed && n != except) notify(i, data) }
    }
}
