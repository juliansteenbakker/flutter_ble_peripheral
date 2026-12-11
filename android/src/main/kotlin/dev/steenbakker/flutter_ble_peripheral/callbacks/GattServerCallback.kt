/*
 * Copyright (c) 2020. Julian Steenbakker.
 * All rights reserved. Use of this source code is governed by a
 * BSD-style license that can be found in the LICENSE file.
 */

package dev.steenbakker.flutter_ble_peripheral.callbacks

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.os.Looper
import dev.steenbakker.flutter_ble_peripheral.handlers.DataReceivedHandler
import dev.steenbakker.flutter_ble_peripheral.handlers.MtuChangedHandler
import dev.steenbakker.flutter_ble_peripheral.handlers.PeripheralStateChangedHandler
import dev.steenbakker.flutter_ble_peripheral.models.GattCharacteristicRequest
import dev.steenbakker.flutter_ble_peripheral.models.PeripheralState
import io.flutter.Log
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Bridges the GATT server between Android and Flutter.
 *
 * Two sets of devices are tracked, because they answer different questions:
 * [getConnectedDevices] is every central with a link to this peripheral, while
 * [getSubscribedDevices] is the subset that wrote the CCCD to ask for
 * notifications. Only the latter can be notified, so it is what `sendData`
 * checks.
 *
 * Android calls in on binder threads, while `sendData` and the method calls
 * read this state on the main thread, so every callback does its work there.
 */
class GattServerCallback(
    private val peripheralStateChangedHandler: PeripheralStateChangedHandler,
    private val dataReceivedHandler: DataReceivedHandler?,
    private val mtuChangedHandler: MtuChangedHandler?,
    characteristics: List<GattCharacteristicRequest>
) : BluetoothGattServerCallback() {

    /** The uuids a central may write to. */
    private var writableUuids: Set<UUID> =
        characteristics.filter { it.canWrite }.map { it.uuid }.toSet()

    /** The uuids a central may subscribe to. */
    private var notifyingUuids: Set<UUID> =
        characteristics.filter { it.canNotify }.map { it.uuid }.toSet()

    private companion object {
        /** Client Characteristic Configuration Descriptor. */
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** The ATT MTU a link starts with until the central negotiates another. */
        const val DEFAULT_MTU = 23
    }

    private val tag = "GattServerCallback"
    private val main = Handler(Looper.getMainLooper())
    private val connectedDevices = mutableSetOf<BluetoothDevice>()

    /** Set once the server is closed, so work already posted for it is dropped. */
    private var retired = false

    /**
     * The centrals subscribed to each notifying characteristic.
     *
     * Per characteristic rather than one set, since a central may take one
     * characteristic of a service and leave another, and `sendData` may only
     * notify those that asked for the one it is sending on.
     */
    private val subscribedDevices = mutableMapOf<UUID, MutableSet<BluetoothDevice>>()

    /**
     * The subscriptions, by device address and characteristic, that asked for
     * indications rather than notifications. A central that enabled only
     * indications drops a notification. Only touched on the main thread, where
     * `sendData` reads it.
     */
    private val indicatedDevices = mutableSetOf<Pair<String, UUID>>()

    /**
     * Long writes arrive as a series of prepared chunks that only take effect on
     * execute, keyed here by device address and characteristic uuid.
     */
    private val preparedWrites = mutableMapOf<Pair<String, UUID>, ByteArrayOutputStream>()

    /**
     * The MTU of each central whose connection this server saw, keyed by device
     * address. Only touched on the main thread, where `sendData` reads it.
     */
    private val mtus = mutableMapOf<String, Int>()

    /** Sends a response to a central. Set by the manager that owns the server. */
    var sendResponse: (device: BluetoothDevice?, requestId: Int, status: Int, offset: Int, value: ByteArray?) -> Unit =
            { _, _, _, _, _ -> }

    /** The current value of a characteristic, used to answer read requests. */
    var readCharacteristicValue: (uuid: UUID) -> ByteArray? = { null }

    /** Called when a notification has been acknowledged, so the next may be sent. */
    var onNotificationSent: (device: BluetoothDevice) -> Unit = { }

    /** Called when a central disconnects, so its pending notifications can go. */
    var onDisconnected: (device: BluetoothDevice) -> Unit = { }

    /**
     * Called whenever a characteristic gains its first subscribed central or
     * loses its last one, with whether anything is subscribed at all.
     */
    var onSubscriptionChanged: (uuid: UUID, subscribed: Boolean, anySubscribed: Boolean) -> Unit =
            { _, _, _ -> }

    /** Called when [device] stops being subscribed to [uuid], so its queued payloads can go. */
    var onUnsubscribed: (device: BluetoothDevice, uuid: UUID) -> Unit = { _, _ -> }

    /** The state to report once the last central is gone. */
    var stateWithoutCentrals: () -> PeripheralState = { PeripheralState.advertising }

    /** Called with the service the stack answered for and whether it accepted it. */
    var onServiceAdded: (service: BluetoothGattService?, success: Boolean) -> Unit = { _, _ -> }

    /**
     * Switch to the characteristics of a replacement service. Every subscription
     * ends with the old service, since a central has to discover the new one and
     * subscribe again.
     */
    fun serve(characteristics: List<GattCharacteristicRequest>) {
        clearSubscriptions()
        preparedWrites.clear()
        writableUuids = characteristics.filter { it.canWrite }.map { it.uuid }.toSet()
        notifyingUuids = characteristics.filter { it.canNotify }.map { it.uuid }.toSet()
    }

    /** Drop every subscription, reporting each characteristic that had one. */
    fun clearSubscriptions() {
        val uuids = subscribedDevices.filterValues { it.isNotEmpty() }.keys.toList()
        subscribedDevices.clear()
        uuids.forEach { onSubscriptionChanged(it, false, false) }
    }

    override fun onConnectionStateChange(device: BluetoothDevice?, status: Int, newState: Int) {
        super.onConnectionStateChange(device, status, newState)
        main.post {
            if (retired) return@post
            Log.i(tag, "onConnectionStateChange: device=${device?.address}, status=$status, newState=$newState")

            if (device == null) {
                Log.w(tag, "onConnectionStateChange called with null device")
                return@post
            }

            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(tag, "onConnectionStateChange with non-success status: $status for device ${device.address}")
                // A link that drops with an error, such as a supervision timeout,
                // is still gone. A failed connect also arrives as a disconnect; it
                // has nothing to clean up and only publishes the state again.
                if (newState != BluetoothProfile.STATE_DISCONNECTED) return@post
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.i(tag, "Device connected: ${device.address}")
                    connectedDevices.add(device)
                    mtus.getOrPut(device.address) { DEFAULT_MTU }
                    peripheralStateChangedHandler.publish(PeripheralState.connected)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.i(tag, "Device disconnected: ${device.address}")
                    connectedDevices.remove(device)
                    // A disconnected central cannot still be subscribed to anything,
                    // and its half-finished long writes are gone with it.
                    for ((uuid, subscribers) in subscribedDevices) {
                        if (subscribers.remove(device)) {
                            onUnsubscribed(device, uuid)
                            onSubscriptionChanged(
                                    uuid,
                                    subscribers.isNotEmpty(),
                                    hasSubscribedDevices()
                            )
                        }
                    }
                    preparedWrites.keys.filter { it.first == device.address }
                            .forEach { preparedWrites.remove(it) }
                    indicatedDevices.removeAll { it.first == device.address }
                    mtus.remove(device.address)
                    onDisconnected(device)
                    if (connectedDevices.isEmpty()) {
                        mtuChangedHandler?.clear()
                        peripheralStateChangedHandler.publish(stateWithoutCentrals())
                    }
                }
                BluetoothProfile.STATE_CONNECTING -> Log.i(tag, "Device connecting: ${device.address}")
                BluetoothProfile.STATE_DISCONNECTING -> Log.i(tag, "Device disconnecting: ${device.address}")
                else -> Log.w(tag, "Unknown connection state: $newState for device ${device.address}")
            }
        }
    }

    /**
     * Reports a service the stack refused.
     *
     * Without this a rejected service simply never appears, and the peripheral
     * advertises a service uuid it does not actually serve.
     */
    override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
        super.onServiceAdded(status, service)
        if (status == BluetoothGatt.GATT_SUCCESS) {
            Log.i(tag, "Serving ${service?.uuid}")
        } else {
            Log.e(tag, "Failed to add service ${service?.uuid}, status $status")
        }
        onServiceAdded(service, status == BluetoothGatt.GATT_SUCCESS)
    }

    override fun onCharacteristicReadRequest(
        device: BluetoothDevice?,
        requestId: Int,
        offset: Int,
        characteristic: BluetoothGattCharacteristic?
    ) {
        super.onCharacteristicReadRequest(device, requestId, offset, characteristic)
        main.post {
            if (retired) return@post
            Log.i(tag, "Read request from ${device?.address} for characteristic ${characteristic?.uuid}")

            val uuid = characteristic?.uuid
            if (uuid == null) {
                sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                return@post
            }

            val value = readCharacteristicValue(uuid) ?: ByteArray(0)
            // A central reading a value longer than the MTU comes back for the rest
            // with a growing offset, so only the tail is returned each time.
            if (offset > value.size) {
                sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return@post
            }
            sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
        }
    }

    override fun onCharacteristicWriteRequest(
        device: BluetoothDevice?,
        requestId: Int,
        characteristic: BluetoothGattCharacteristic?,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray?
    ) {
        super.onCharacteristicWriteRequest(device, requestId, characteristic, preparedWrite, responseNeeded, offset, value)
        main.post {
            if (retired) return@post
            Log.i(tag, "Write request from ${device?.address} for characteristic ${characteristic?.uuid}")

            val uuid = characteristic?.uuid
            if (device == null || uuid == null || !writableUuids.contains(uuid)) {
                Log.w(tag, "Write to unsupported characteristic: $uuid")
                if (responseNeeded) {
                    sendResponse(device, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null)
                }
                return@post
            }

            if (preparedWrite) {
                // Hold the chunk until the central executes the write.
                val buffer = preparedWrites.getOrPut(device.address to uuid) { ByteArrayOutputStream() }
                if (offset != buffer.size()) {
                    Log.w(tag, "Prepared write out of order: offset $offset, have ${buffer.size()}")
                    preparedWrites.remove(device.address to uuid)
                    if (responseNeeded) {
                        sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                    }
                    return@post
                }
                value?.let { buffer.write(it) }
                // The prepare write response has to echo back what was queued.
                if (responseNeeded) {
                    sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
                return@post
            }

            publishReceived(uuid, value)
            if (responseNeeded) {
                sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }
    }

    override fun onDescriptorReadRequest(
        device: BluetoothDevice?,
        requestId: Int,
        offset: Int,
        descriptor: BluetoothGattDescriptor?
    ) {
        super.onDescriptorReadRequest(device, requestId, offset, descriptor)
        main.post {
            if (retired) return@post
            Log.i(tag, "Descriptor read request from ${device?.address} for descriptor ${descriptor?.uuid}")

            // Report whether this central is subscribed, rather than the descriptor's
            // shared value, which is the same object for every central.
            val isCccd = descriptor?.uuid == CCCD_UUID
            val subscribers = descriptor?.characteristic?.uuid?.let { subscribedDevices[it] }
            val value = if (isCccd && device != null && subscribers?.contains(device) == true) {
                if (wantsIndication(device, descriptor.characteristic.uuid)) {
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                } else {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                }
            } else if (isCccd) {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            } else {
                @Suppress("DEPRECATION")
                descriptor?.value
            }

            sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }
    }

    override fun onDescriptorWriteRequest(
        device: BluetoothDevice?,
        requestId: Int,
        descriptor: BluetoothGattDescriptor?,
        preparedWrite: Boolean,
        responseNeeded: Boolean,
        offset: Int,
        value: ByteArray?
    ) {
        super.onDescriptorWriteRequest(device, requestId, descriptor, preparedWrite, responseNeeded, offset, value)
        main.post {
            if (retired) return@post
            Log.i(tag, "Descriptor write request from ${device?.address} for descriptor ${descriptor?.uuid}")

            val isCccd = descriptor?.uuid == CCCD_UUID
            val characteristicUuid = descriptor?.characteristic?.uuid
            val notifies = characteristicUuid != null && notifyingUuids.contains(characteristicUuid)

            if (isCccd && notifies && device != null && value != null && value.isNotEmpty()) {
                // Bit 0 is notify, bit 1 is indicate. Either means this central
                // wants what sendData sends on this characteristic.
                val bits = value[0].toInt()
                val wants = bits and 0x03 != 0
                // Indicate only where the characteristic supports it, and not when the
                // central also enabled notifications the characteristic can send.
                val properties = descriptor.characteristic.properties
                val canIndicate = properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                val canNotify = properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                val indicate = canIndicate && bits and 0x02 != 0 && (bits and 0x01 == 0 || !canNotify)
                val key = device.address to characteristicUuid!!
                if (indicate) indicatedDevices.add(key) else indicatedDevices.remove(key)
                val subscribers = subscribedDevices.getOrPut(characteristicUuid) { mutableSetOf() }
                val changed = if (wants) subscribers.add(device) else subscribers.remove(device)
                Log.i(tag, "${device.address} ${if (wants) "subscribed to" else "unsubscribed from"} $characteristicUuid")
                if (changed && !wants) onUnsubscribed(device, characteristicUuid)
                if (changed) {
                    onSubscriptionChanged(
                            characteristicUuid,
                            subscribers.isNotEmpty(),
                            hasSubscribedDevices()
                    )
                }
            }

            if (responseNeeded) {
                sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }
    }

    override fun onMtuChanged(device: BluetoothDevice?, mtu: Int) {
        super.onMtuChanged(device, mtu)
        Log.i(tag, "MTU changed to $mtu for device ${device?.address}")

        main.post {
            if (retired) return@post
            device?.address?.let { mtus[it] = mtu }
            mtuChangedHandler?.publish(mtu)
        }
    }

    override fun onNotificationSent(device: BluetoothDevice?, status: Int) {
        super.onNotificationSent(device, status)
        main.post {
            if (retired) return@post
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(tag, "Notification to ${device?.address} failed with status $status")
            }
            device?.let { onNotificationSent(it) }
        }
    }

    override fun onExecuteWrite(device: BluetoothDevice?, requestId: Int, execute: Boolean) {
        super.onExecuteWrite(device, requestId, execute)
        main.post {
            if (retired) return@post
            Log.i(tag, "Execute write from ${device?.address}, execute: $execute")

            val address = device?.address
            if (address != null) {
                val keys = preparedWrites.keys.filter { it.first == address }
                for (key in keys) {
                    val buffer = preparedWrites.remove(key) ?: continue
                    if (execute) {
                        publishReceived(key.second, buffer.toByteArray())
                    }
                }
            }

            sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }
    }

    /** Forwards what a central wrote to a writable characteristic to Flutter. */
    private fun publishReceived(uuid: UUID, data: ByteArray?) {
        if (data == null || data.isEmpty()) return
        Log.i(tag, "Received ${data.size} bytes on $uuid")
        Handler(Looper.getMainLooper()).post {
            dataReceivedHandler?.publish(uuid, data)
        }
    }

    /** Drops whatever this callback still has posted. Call on the main thread. */
    fun retire() {
        retired = true
    }

    fun getConnectedDevices(): Set<BluetoothDevice> = connectedDevices.toSet()

    fun hasConnectedDevices(): Boolean = connectedDevices.isNotEmpty()

    /**
     * The centrals subscribed to [uuid], which is who `sendData` reaches when it
     * sends on that characteristic.
     */
    fun getSubscribedDevices(uuid: UUID): Set<BluetoothDevice> =
            subscribedDevices[uuid]?.toSet() ?: emptySet()

    /** The centrals subscribed to any characteristic of this service. */
    fun getSubscribedDevices(): Set<BluetoothDevice> =
            subscribedDevices.values.flatten().toSet()

    /**
     * The ATT MTU of the link to [device], or null for a link that was already up
     * before this server opened, whose MTU exchange it never saw.
     */
    fun getMtu(device: BluetoothDevice): Int? = mtus[device.address]

    /** Whether [device] enabled indications rather than notifications on [uuid]. */
    fun wantsIndication(device: BluetoothDevice, uuid: UUID): Boolean =
            indicatedDevices.contains(device.address to uuid)

    fun hasSubscribedDevices(): Boolean =
            subscribedDevices.values.any { it.isNotEmpty() }
}
