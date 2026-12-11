/*
 * Copyright (c) 2020. Julian Steenbakker.
 * All rights reserved. Use of this source code is governed by a
 * BSD-style license that can be found in the LICENSE file.
 */

package dev.steenbakker.flutter_ble_peripheral

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.PeriodicAdvertisingParameters
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import androidx.core.content.edit
import dev.steenbakker.flutter_ble_peripheral.callbacks.GattServerCallback
import dev.steenbakker.flutter_ble_peripheral.callbacks.PeripheralAdvertisingCallback
import dev.steenbakker.flutter_ble_peripheral.callbacks.PeripheralAdvertisingSetCallback
import dev.steenbakker.flutter_ble_peripheral.handlers.DataReceivedHandler
import dev.steenbakker.flutter_ble_peripheral.handlers.MtuChangedHandler
import dev.steenbakker.flutter_ble_peripheral.handlers.SubscriptionChangedHandler
import dev.steenbakker.flutter_ble_peripheral.handlers.PeripheralStateChangedHandler
import dev.steenbakker.flutter_ble_peripheral.models.PeripheralBluetoothState
import dev.steenbakker.flutter_ble_peripheral.models.PeripheralState
import dev.steenbakker.flutter_ble_peripheral.models.GattServiceRequest
import dev.steenbakker.flutter_ble_peripheral.models.SendResult
import io.flutter.Log
import java.util.UUID

/**
 * BLE Peripheral manager responsible for low-level Bluetooth LE peripheral operations.
 *
 * Responsibilities:
 * - Manage BLE advertising (both legacy and advertising sets).
 * - Handle Bluetooth adapter state and permissions.
 * - Manage GATT server for bidirectional communication with centrals.
 * - Coordinate with Flutter handlers for state changes, data received, and MTU changes.
 */
class FlutterBlePeripheralManager(
    private val context: Context,
    private val peripheralStateChangedHandler: PeripheralStateChangedHandler,
    private val dataReceivedHandler: DataReceivedHandler?,
    private val mtuChangedHandler: MtuChangedHandler?,
    private val subscriptionChangedHandler: SubscriptionChangedHandler?
) {

    companion object {
        /** Request code for Bluetooth enable intent. */
        const val REQUEST_ENABLE_BT = 4

        /** Request code for Bluetooth permission requests. */
        const val REQUEST_PERMISSION_BT = 8

        /** Tag for logging purposes. */
        private const val TAG = "FlutterBlePeripheralMgr"

        /** Client Characteristic Configuration Descriptor UUID for enabling notifications/indications. */
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    /** Bluetooth manager for accessing the BLE adapter. */
    var mBluetoothManager: BluetoothManager? = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    /**
     * The adapter's LE advertiser, looked up on every use.
     *
     * The adapter hands out null while Bluetooth is off, so an advertiser kept from
     * a moment it was off would stay null after it came back on.
     */
    val mBluetoothLeAdvertiser: BluetoothLeAdvertiser?
        get() = mBluetoothManager?.adapter?.bluetoothLeAdvertiser

    /**
     * Callers waiting on the permission dialog that is open.
     *
     * Android shows one request at a time and cancels a second one, so every
     * caller that arrives while it is open waits on the same answer.
     */
    private val permissionResultCallbacks = mutableListOf<(PeripheralBluetoothState) -> Unit>()

    /** Callers waiting on the enable Bluetooth dialog that is open, as above. */
    private val bluetoothEnabledCallbacks = mutableListOf<(Boolean) -> Unit>()

    /** GATT server instance for handling connections from centrals. */
    private var mBluetoothGattServer: BluetoothGattServer? = null

    /** Callback handler for GATT server events. */
    private var gattServerCallback: GattServerCallback? = null

    /**
     * The state to report once the last central disconnects: advertising only
     * while the advertisement is still on air. Set by the plugin, which owns it.
     */
    var stateWithoutCentrals: () -> PeripheralState = { PeripheralState.advertising }

    /**
     * Payloads waiting to go out per central, each with the characteristic it
     * goes out on.
     *
     * Android accepts one notification per central at a time, whichever
     * characteristic it is for, and acknowledges it with onNotificationSent;
     * sending again before that drops the payload, so back-to-back calls to
     * [sendData] are queued instead. The queue is per central rather than per
     * characteristic for that same reason.
     */
    private val notifyQueues = mutableMapOf<String, ArrayDeque<Pair<UUID, ByteArray>>>()

    /** The centrals with a notification in flight, awaiting onNotificationSent. */
    private val notifyInFlight = mutableSetOf<String>()

    /**
     * The last payload [sendData] was given per characteristic, returned to a
     * central that reads that one.
     */
    private val lastSentValues = mutableMapOf<UUID, ByteArray>()

    /** The characteristics being served, by uuid. */
    private val servedCharacteristics = mutableMapOf<UUID, BluetoothGattCharacteristic>()

    /** The uuids of the characteristics `sendData` can deliver on. */
    private val notifyingUuids = mutableSetOf<UUID>()

    /** The service the stack accepted, so a start asking for the same one keeps it. */
    private var servedRequest: GattServiceRequest? = null

    /** A service the stack has not answered for yet, with the start waiting on it. */
    private class PendingServiceAdd(
        val service: BluetoothGattService,
        val request: GattServiceRequest,
        var onResult: ((String?) -> Unit)?
    )

    /**
     * The stack takes one service add at a time and answers it with whichever
     * service is pending by then, so a second add waits in [queuedAdd] until
     * the first one is answered.
     */
    private var pendingAdd: PendingServiceAdd? = null
    private var queuedAdd: Pair<GattServiceRequest, (String?) -> Unit>? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    // Permissions for Bluetooth API > 31
    @RequiresApi(Build.VERSION_CODES.S)
    private fun hasBluetoothAdvertisePermission(context: Context): Boolean {
        return (context.checkSelfPermission(
            Manifest.permission.BLUETOOTH_ADVERTISE
        )
                == PackageManager.PERMISSION_GRANTED)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun hasBluetoothConnectPermission(context: Context): Boolean {
        return (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED)
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun hasLocationFinePermission(context: Context): Boolean {
        return (context.checkSelfPermission(
            Manifest.permission.ACCESS_FINE_LOCATION
        )
                == PackageManager.PERMISSION_GRANTED)
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun hasLocationCoarsePermission(context: Context): Boolean {
        return (context.checkSelfPermission(
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
                == PackageManager.PERMISSION_GRANTED)
    }

    /**
     * Start BLE advertising using the legacy advertising API.
     *
     * Optionally creates a GATT server with TX/RX characteristics for bidirectional communication.
     *
     * @param peripheralData The advertise data to broadcast
     * @param peripheralSettings The advertise settings (mode, power, timeout, etc.)
     * @param peripheralResponse Optional scan response data
     * @param mAdvertiseCallback Callback for advertising events
     * @param gattService Optional GATT service to serve alongside the advertisement
     * @param onServiceAdded Called on the main thread as [addService] describes
     */
    fun start(
        peripheralData: AdvertiseData,
        peripheralSettings: AdvertiseSettings,
        peripheralResponse: AdvertiseData?,
        mAdvertiseCallback: PeripheralAdvertisingCallback,
        gattService: GattServiceRequest? = null,
        onServiceAdded: (error: String?) -> Unit = { }
    ) {
        val advertiser = mBluetoothLeAdvertiser ?: throw BluetoothOffException()

        // Added first, so a service Android refuses fails the start before anything goes on air.
        gattService?.let { addService(it, onServiceAdded) }

        advertiser.startAdvertising(
                peripheralSettings,
                peripheralData,
                peripheralResponse,
                mAdvertiseCallback
        )
    }

    /**
     * Start BLE advertising using the Advertising Set API (Android O+).
     *
     * Supports extended advertising features like multiple PHYs and periodic advertising.
     * Optionally creates a GATT server with TX/RX characteristics for bidirectional communication.
     *
     * @param advertiseData The advertise data to broadcast
     * @param advertiseSettingsSet The advertising set parameters
     * @param peripheralResponse Optional scan response data
     * @param periodicResponse Optional periodic advertising data
     * @param periodicResponseSettings Optional periodic advertising parameters
     * @param maxExtendedAdvertisingEvents Maximum number of extended advertising events (0 = no limit)
     * @param duration Duration in 10ms units (0 = no time limit)
     * @param mAdvertiseSetCallback Callback for advertising set events
     * @param gattService Optional GATT service to serve alongside the advertisement
     * @param onServiceAdded Called on the main thread as [addService] describes
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun startSet(
        advertiseData: AdvertiseData,
        advertiseSettingsSet: AdvertisingSetParameters,
        peripheralResponse: AdvertiseData?,
        periodicResponse: AdvertiseData?,
        periodicResponseSettings: PeriodicAdvertisingParameters?,
        maxExtendedAdvertisingEvents: Int = 0,
        duration: Int = 0,
        mAdvertiseSetCallback: PeripheralAdvertisingSetCallback,
        gattService: GattServiceRequest? = null,
        onServiceAdded: (error: String?) -> Unit = { }
    ) {
        val advertiser = mBluetoothLeAdvertiser ?: throw BluetoothOffException()

        gattService?.let { addService(it, onServiceAdded) }

        advertiser.startAdvertisingSet(
                advertiseSettingsSet,
                advertiseData,
                peripheralResponse,
                periodicResponseSettings,
                periodicResponse,
                duration,
                maxExtendedAdvertisingEvents,
                mAdvertiseSetCallback,
        )
    }

    /**
     * Stop legacy BLE advertising and close GATT server.
     *
     * @param advertisingCallback The callback used when starting advertising
     */
    fun stop(advertisingCallback: AdvertiseCallback) {
        stopAdvertisement(advertisingCallback)
        closeGattServer()
    }

    /** Stop a legacy advertisement and leave the GATT server running. */
    fun stopAdvertisement(advertisingCallback: AdvertiseCallback) {
        try {
            mBluetoothLeAdvertiser?.stopAdvertising(advertisingCallback)
        } catch (e: IllegalStateException) {
            // Thrown while the adapter is turning off, which ends every advertisement anyway.
        }
    }

    /**
     * Stop advertising set (Android O+) and close GATT server.
     *
     * @param advertisingSetCallback The callback used when starting the advertising set
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun stopSet(advertisingSetCallback: AdvertisingSetCallback) {
        stopAdvertisementSet(advertisingSetCallback)
        closeGattServer()
    }

    /** Stop an advertising set and leave the GATT server running. */
    @RequiresApi(Build.VERSION_CODES.O)
    fun stopAdvertisementSet(advertisingSetCallback: AdvertisingSetCallback) {
        try {
            mBluetoothLeAdvertiser?.stopAdvertisingSet(advertisingSetCallback)
        } catch (e: IllegalStateException) {
            // Thrown while the adapter is turning off, which ends every advertisement anyway.
        }
    }

    /**
     * Serve the GATT service Dart asked for, replacing the one served before.
     *
     * @param request The service and characteristic uuids chosen by the caller
     * @param onResult Called on the main thread with null once the service is served or a newer start
     * replaced this one, or with why it is not served
     * @throws IllegalStateException when the server cannot be opened
     */
    fun addService(request: GattServiceRequest, onResult: (error: String?) -> Unit) {
        val pending = pendingAdd
        if (pending != null) {
            // Only a newer start adds a service, so the older ones stop waiting.
            pending.onResult?.invoke(null)
            queuedAdd?.second?.invoke(null)
            if (pending.request == request) {
                pending.onResult = onResult
                queuedAdd = null
            } else {
                pending.onResult = null
                queuedAdd = request to onResult
            }
            return
        }

        if (request == servedRequest) {
            onResult(null)
            return
        }

        val serviceUuid = request.serviceUuid
        val existing = gattServerCallback
        val callback = existing ?: GattServerCallback(
            peripheralStateChangedHandler,
            dataReceivedHandler,
            mtuChangedHandler,
            request.characteristics
        ).also { created ->
            created.sendResponse = { device, requestId, status, offset, value ->
                mBluetoothGattServer?.sendResponse(device, requestId, status, offset, value)
            }
            // A read gets the last value sendData pushed, so a central that
            // subscribes late can still pick it up.
            created.readCharacteristicValue = { uuid ->
                lastSentValues[uuid]
            }
            created.onNotificationSent = { device -> onNotificationSent(device) }
            // An acknowledgement for a link that dropped may never come, and
            // a central that reconnects should not get what was meant for the
            // previous link.
            created.onDisconnected = { device ->
                notifyQueues.remove(device.address)
                notifyInFlight.remove(device.address)
            }
            created.onSubscriptionChanged = { uuid, subscribed, anySubscribed ->
                subscriptionChangedHandler?.publish(uuid, subscribed, anySubscribed)
            }
            // The stack answers on a binder thread. A server closed since then is ignored.
            created.onServiceAdded = { service, success ->
                mainHandler.post {
                    if (gattServerCallback === created) onServiceAdded(service, success)
                }
            }
            // What was queued for a characteristic a central left is not for it
            // any more, even if it subscribes again later.
            created.onUnsubscribed = { device, uuid ->
                notifyQueues[device.address]?.removeAll { it.first == uuid }
            }
            created.stateWithoutCentrals = { stateWithoutCentrals() }
            gattServerCallback = created
        }

        val server = mBluetoothGattServer
            ?: mBluetoothManager?.openGattServer(context, callback)?.also {
                mBluetoothGattServer = it
                Log.i(TAG, "GATT server opened")
            }
            ?: throw IllegalStateException("Could not open the GATT server")

        if (existing != null) {
            // Adding next to the old service would serve the uuid twice, and the
            // callback would still accept writes and subscriptions for the old layout only.
            server.clearServices()
            servedRequest = null
            callback.serve(request.characteristics)
            notifyQueues.clear()
            lastSentValues.clear()
        }

        servedCharacteristics.clear()
        notifyingUuids.clear()

        val service = BluetoothGattService(
            serviceUuid,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        for (wanted in request.characteristics) {
            val characteristic = BluetoothGattCharacteristic(
                wanted.uuid,
                wanted.androidProperties,
                wanted.androidPermissions
            )

            // A central subscribes by writing the CCCD, so a characteristic
            // that notifies needs one to subscribe through.
            if (wanted.canNotify) {
                characteristic.addDescriptor(
                    BluetoothGattDescriptor(
                        CCCD_UUID,
                        BluetoothGattDescriptor.PERMISSION_READ or
                            BluetoothGattDescriptor.PERMISSION_WRITE
                    )
                )
                notifyingUuids.add(wanted.uuid)
            }

            service.addCharacteristic(characteristic)
            servedCharacteristics[wanted.uuid] = characteristic
        }

        pendingAdd = PendingServiceAdd(service, request, onResult)
        if (!server.addService(service)) {
            pendingAdd = null
            forgetService()
            mainHandler.post { onResult("Android refused to add the GATT service $serviceUuid") }
            return
        }
        Log.i(TAG, "Adding GATT service $serviceUuid with ${request.characteristics.size} characteristic(s)")
    }

    private fun onServiceAdded(service: BluetoothGattService?, success: Boolean) {
        val pending = pendingAdd
        if (pending == null || service?.uuid != pending.service.uuid) return
        pendingAdd = null

        if (success) {
            servedRequest = pending.request
            pending.onResult?.invoke(null)
        } else {
            forgetService()
            pending.onResult?.invoke("Android refused to add the GATT service ${pending.request.serviceUuid}")
        }

        queuedAdd?.let { (request, onResult) ->
            queuedAdd = null
            try {
                addService(request, onResult)
            } catch (e: IllegalStateException) {
                onResult(e.message)
            }
        }
    }

    /** Drop the layout of a service the stack did not take. */
    private fun forgetService() {
        servedRequest = null
        servedCharacteristics.clear()
        notifyingUuids.clear()
        gattServerCallback?.serve(emptyList())
    }

    /**
     * Send data to the subscribed centrals via the TX characteristic.
     *
     * The payload is queued per central rather than pushed straight out:
     * Android only accepts one notification per central at a time, and sending
     * again before onNotificationSent arrives silently drops it.
     *
     * @param data The data to send
     * @return true if the data was queued for at least one central
     */
    fun sendData(data: ByteArray, characteristicUuid: UUID? = null): SendResult {
        val callback = gattServerCallback

        if (mBluetoothGattServer == null || callback == null || notifyingUuids.isEmpty()) {
            Log.e(TAG, "Cannot send data: no GATT server is running")
            return SendResult.NoServer
        }

        // Without a uuid there is an answer only while the service notifies on
        // exactly one characteristic, which is the case for the default pair.
        val uuid = characteristicUuid
            ?: notifyingUuids.singleOrNull()
            ?: return SendResult.AmbiguousCharacteristic

        if (!notifyingUuids.contains(uuid)) {
            Log.w(TAG, "Cannot send data: $uuid is not a notifying characteristic")
            return SendResult.UnknownCharacteristic
        }

        val devices = callback.getSubscribedDevices(uuid)
        if (devices.isEmpty()) {
            Log.w(TAG, "Cannot send data: no central is subscribed to $uuid")
            return SendResult.NotSubscribed
        }

        // A notification carries at most the MTU minus its three byte header,
        // and never more than an attribute's 512 bytes. Android would cut a
        // longer one short, or from API 33 refuse it. A central whose MTU is
        // unknown is not held to the default, which may be wrong for it.
        val smallestMtu = devices.mapNotNull { callback.getMtu(it) }.minOrNull()
        val limit = if (smallestMtu == null) 512 else minOf(smallestMtu - 3, 512)
        if (data.size > limit) {
            Log.w(TAG, "Cannot send data: ${data.size} bytes is more than the $limit a subscribed central takes")
            return SendResult.TooLarge
        }

        lastSentValues[uuid] = data
        devices.forEach { device ->
            notifyQueues.getOrPut(device.address) { ArrayDeque() }.addLast(uuid to data)
            drainNotifyQueue(device)
        }
        Log.i(TAG, "Data queued for ${devices.size} device(s) on $uuid")
        return SendResult.Sent
    }

    /**
     * Sends the next queued payload to [device], if it is not already busy.
     *
     * A payload the stack rejects gets no acknowledgement, so the one after it
     * is tried straight away rather than waiting for the next [sendData].
     */
    private tailrec fun drainNotifyQueue(device: BluetoothDevice) {
        val server = mBluetoothGattServer ?: return
        if (notifyInFlight.contains(device.address)) return

        val queue = notifyQueues[device.address] ?: return
        val (uuid, next) = queue.removeFirstOrNull() ?: return
        val characteristic = servedCharacteristics[uuid] ?: return drainNotifyQueue(device)

        val confirm = gattServerCallback?.wantsIndication(device, uuid) == true
        notifyInFlight.add(device.address)
        try {
            val sent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(device, characteristic, confirm, next) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = next
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(device, characteristic, confirm)
            }
            if (!sent) {
                // Nothing will acknowledge a notification that was never sent.
                Log.w(TAG, "Notification to ${device.address} was rejected")
                notifyInFlight.remove(device.address)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending data: ${e.message}")
            notifyInFlight.remove(device.address)
        }
        if (!notifyInFlight.contains(device.address)) drainNotifyQueue(device)
    }

    /** Called once a central has acknowledged a notification. */
    private fun onNotificationSent(device: BluetoothDevice) {
        notifyInFlight.remove(device.address)
        drainNotifyQueue(device)
    }

    /**
     * Close the GATT server and clean up resources.
     */
    fun closeGattServer() {
        try {
            gattServerCallback?.retire()
            // Closing drops every central without a callback, so their
            // subscriptions are reported as ended here.
            gattServerCallback?.clearSubscriptions()
            val waiting = listOfNotNull(pendingAdd?.onResult, queuedAdd?.second)
            pendingAdd = null
            queuedAdd = null
            waiting.forEach { it(null) }
            mBluetoothGattServer?.clearServices()
            mBluetoothGattServer?.close()
            mBluetoothGattServer = null
            gattServerCallback = null
            servedRequest = null
            servedCharacteristics.clear()
            notifyingUuids.clear()
            notifyQueues.clear()
            notifyInFlight.clear()
            lastSentValues.clear()
            mtuChangedHandler?.clear()
            subscriptionChangedHandler?.clear()
            Log.i(TAG, "GATT server closed")
        } catch (e: Exception) {
            Log.e(TAG, "Error closing GATT server: ${e.message}")
        }
    }

    /**
     * Check if GATT server is running.
     */
    fun isGattServerRunning(): Boolean {
        return mBluetoothGattServer != null
    }

    /**
     * Whether any central holds a connection to the GATT server.
     *
     * A connected central is not necessarily one that can be notified; see
     * [hasSubscribedDevices].
     */
    fun hasConnectedDevices(): Boolean {
        return gattServerCallback?.hasConnectedDevices() ?: false
    }

    /**
     * Whether any central subscribed to the TX characteristic, which is the
     * state in which [sendData] can deliver.
     */
    fun hasSubscribedDevices(uuid: UUID): Boolean {
        return gattServerCallback?.getSubscribedDevices(uuid)?.isNotEmpty() ?: false
    }

    /** Whether any central is subscribed to any notifying characteristic. */
    fun hasSubscribedDevices(): Boolean {
        return gattServerCallback?.hasSubscribedDevices() ?: false
    }

    /**
     * Checks whether Bluetooth is currently enabled.
     *
     * @return `true` if enabled, `false` otherwise
     */
    fun isBluetoothEnabled(): Boolean {
        return mBluetoothManager?.adapter?.isEnabled ?: false
    }

    /**
     * Checks whether the required permissions are granted, without a rationale check.
     *
     * Unlike [getMissingPermissions] this only needs a [Context], so it can be used
     * outside of an activity, for example when observing the adapter state.
     */
    fun hasRequiredPermissions(context: Context): Boolean {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                hasBluetoothAdvertisePermission(context) && hasBluetoothConnectPermission(context)

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                hasLocationCoarsePermission(context) && hasLocationFinePermission(context)

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                hasLocationCoarsePermission(context)

            else -> true
        }
    }

    /**
     * Attempts to enable Bluetooth without an activity to ask through.
     *
     * Only the programmatic path is available here, which Android 13 removed, so
     * from a service on Tiramisu and above the adapter has to already be on.
     *
     * @return Whether Bluetooth is on now.
     */
    fun enableBluetooth(): Boolean {
        if (isBluetoothEnabled()) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return false
        @Suppress("DEPRECATION")
        mBluetoothManager?.adapter?.enable()
        return isBluetoothEnabled()
    }

    /**
     * Attempts to enable Bluetooth on the device.
     *
     * If [callback] is not null, shows the system dialog to request user approval.
     * If [callback] is null and the Android version is below Tiramisu, enables Bluetooth programmatically.
     *
     * @param activity Activity to use for launching the enable dialog
     * @param callback Response on intent to enable bluetooth (pre-Android 13)
     */
    fun enableBluetooth(activity: Activity, callback: ((Boolean) -> Unit)?) {
        if (callback != null) {
            bluetoothEnabledCallbacks.add(callback)
            if (bluetoothEnabledCallbacks.size > 1) return
            ActivityCompat.startActivityForResult(
                activity,
                Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
                REQUEST_ENABLE_BT,
                null
            )
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            @Suppress("DEPRECATION")
            mBluetoothManager!!.adapter.enable()
        }
    }

    /**
     * Returns a list of missing permissions depending on the Android version.
     *
     * @param activity The activity to check permissions against
     * @return List of permission strings that are not currently granted
     */
    fun getMissingPermissions(activity: Activity): List<String> {
        val missingPermissions = mutableListOf<String>()

        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                if (!hasBluetoothAdvertisePermission(activity)) {
                    missingPermissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
                }
                if (!hasBluetoothConnectPermission(activity)) {
                    missingPermissions.add(Manifest.permission.BLUETOOTH_CONNECT)
                }
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                if (!hasLocationFinePermission(activity)) {
                    missingPermissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
                }
                if (!hasLocationCoarsePermission(activity)) {
                    missingPermissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
                }
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                if (!hasLocationCoarsePermission(activity)) {
                    missingPermissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
                }
            }
        }

        return missingPermissions
    }

    /**
     * Checks and optionally requests missing Bluetooth-related permissions.
     *
     * @param activity The activity to request permissions from
     * @param callback Optional callback for async permission result.
     * If `null`, the method just returns the current [PeripheralBluetoothState].
     *
     * @return Current [PeripheralBluetoothState] if no request is needed, or `null` if a request was initiated.
     */
    fun requestPermission(activity: Activity, callback: ((PeripheralBluetoothState) -> Unit)?): PeripheralBluetoothState? {
        val missingPermissions = getMissingPermissions(activity)

        // No missing permissions
        if (missingPermissions.isEmpty()) {
            setPermissionGranted(activity, true)
            return PeripheralBluetoothState.Granted
        }

        val previouslyRequested = getPermissionRequested(activity)
        val previouslyGranted = getPermissionGranted(activity)

        val shouldShowRationale = missingPermissions.any { permission ->
            ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
        }

        val isRevoked = previouslyGranted && missingPermissions.isNotEmpty()

        // Just checking status
        if (callback == null) {
            return when {
                isRevoked -> PeripheralBluetoothState.Denied
                shouldShowRationale -> PeripheralBluetoothState.Denied
                !previouslyRequested -> PeripheralBluetoothState.Denied
                else -> PeripheralBluetoothState.PermanentlyDenied
            }
        }

        // Request permission
        permissionResultCallbacks.add(callback)
        if (permissionResultCallbacks.size > 1) return null
        setPermissionRequested(activity, true)
        ActivityCompat.requestPermissions(
            activity,
            missingPermissions.toTypedArray(),
            REQUEST_PERMISSION_BT
        )

        return null
    }

    /** Answer every caller waiting on the permission dialog. */
    fun completePermissionRequest(state: PeripheralBluetoothState) {
        val callbacks = permissionResultCallbacks.toList()
        permissionResultCallbacks.clear()
        callbacks.forEach { it(state) }
    }

    /** Answer every caller waiting on the enable Bluetooth dialog. */
    fun completeEnableRequest(enabled: Boolean) {
        val callbacks = bluetoothEnabledCallbacks.toList()
        bluetoothEnabledCallbacks.clear()
        callbacks.forEach { it(enabled) }
    }

    /**
     * Returns the current Bluetooth adapter state as a [PeripheralBluetoothState] enum.
     *
     * @return [PeripheralBluetoothState.Unsupported] if adapter is null,
     * [PeripheralBluetoothState.Denied] if disabled, [PeripheralBluetoothState.Ready] if enabled.
     */
    fun getBluetoothState(): PeripheralBluetoothState {
        val adapter = mBluetoothManager?.adapter
        return if (adapter == null) PeripheralBluetoothState.Unsupported
        else if (!adapter.isEnabled) PeripheralBluetoothState.Denied
        else PeripheralBluetoothState.Ready
    }

    /**
     * Ensures Bluetooth is ready before performing BLE operations.
     *
     * - Checks adapter support
     * - Requests permissions if needed
     * - Enables Bluetooth if disabled
     *
     * @param activity The activity context
     * @param onReady Callback executed if Bluetooth is ready
     * @param onError Callback executed with the error [PeripheralBluetoothState]
     */
    /**
     * Ensures Bluetooth is ready without an activity to ask through, which is the
     * position a foreground service or any other background isolate is in.
     *
     * Nothing can be asked for here: a service cannot show the permission dialog
     * or the enable-Bluetooth dialog, so what is already granted and already on is
     * all there is. Advertising and the GATT server themselves need no activity,
     * so a service that was started from a screen which took care of permissions
     * can serve on its own.
     */
    fun ensureBluetoothReady(
        context: Context,
        onReady: () -> Unit,
        onError: (PeripheralBluetoothState) -> Unit
    ) {
        if (getBluetoothState() == PeripheralBluetoothState.Unsupported) {
            onError(PeripheralBluetoothState.Unsupported)
            return
        }

        if (!hasRequiredPermissions(context)) {
            Log.w(TAG, "Cannot start without an activity unless the permissions are already granted")
            onError(PeripheralBluetoothState.Denied)
            return
        }

        if (!enableBluetooth()) {
            onError(PeripheralBluetoothState.TurnedOff)
            return
        }

        onReady()
    }

    /**
     * The activity is looked up again once the permission dialog answers, since a
     * configuration change while it was open replaces the one the request began on.
     */
    fun ensureBluetoothReady(
        currentActivity: () -> Activity?,
        onReady: () -> Unit,
        onError: (PeripheralBluetoothState) -> Unit
    ) {
        if (getBluetoothState() == PeripheralBluetoothState.Unsupported) {
            onError(PeripheralBluetoothState.Unsupported)
            return
        }

        val enableThenReady = {
            val activity = currentActivity()
            when {
                isBluetoothEnabled() -> onReady()
                activity == null -> onError(PeripheralBluetoothState.TurnedOff)
                else -> enableBluetooth(activity) { bluetoothEnabled ->
                    if (bluetoothEnabled) {
                        onReady()
                    } else {
                        onError(PeripheralBluetoothState.TurnedOff)
                    }
                }
            }
        }

        val activity = currentActivity()
        if (activity == null) {
            onError(PeripheralBluetoothState.Denied)
            return
        }

        val permissionState = requestPermission(activity) { permState ->
            if (permState == PeripheralBluetoothState.Granted) {
                enableThenReady()
            } else {
                onError(permState)
            }
        }

        if (permissionState == PeripheralBluetoothState.Granted) {
            enableThenReady()
        }
    }

    /**
     * Persist the permission granted flag in SharedPreferences.
     */
    fun setPermissionGranted(context: Context, granted: Boolean) {
        val prefs = context.getSharedPreferences("flutter_ble_central", Context.MODE_PRIVATE)
        prefs.edit { putBoolean("permission_granted", granted) }
    }

    /**
     * Persist the permission requested flag in SharedPreferences.
     */
    fun setPermissionRequested(context: Context, granted: Boolean) {
        val prefs = context.getSharedPreferences("flutter_ble_central", Context.MODE_PRIVATE)
        prefs.edit { putBoolean("permission_requested", granted) }
    }

    /**
     * Returns whether permission has been granted previously.
     */
    fun getPermissionGranted(context: Context): Boolean {
        val prefs = context.getSharedPreferences("flutter_ble_central", Context.MODE_PRIVATE)
        return prefs.getBoolean("permission_granted", false)
    }

    /**
     * Returns whether permission has been requested previously.
     */
    fun getPermissionRequested(context: Context): Boolean {
        val prefs = context.getSharedPreferences("flutter_ble_central", Context.MODE_PRIVATE)
        return prefs.getBoolean("permission_requested", false)
    }
}

/** Thrown when advertising starts while the adapter has no LE advertiser, because Bluetooth is off. */
class BluetoothOffException : IllegalStateException("Bluetooth is off")
