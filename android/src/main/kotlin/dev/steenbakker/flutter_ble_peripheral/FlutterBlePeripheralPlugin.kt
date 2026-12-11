/*
 * Copyright (c) 2020. Julian Steenbakker.
 * All rights reserved. Use of this source code is governed by a
 * BSD-style license that can be found in the LICENSE file.
 */

package dev.steenbakker.flutter_ble_peripheral

import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.PeriodicAdvertisingParameters
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.provider.Settings
import androidx.core.app.ActivityCompat
import dev.steenbakker.flutter_ble_peripheral.FlutterBlePeripheralManager.Companion.REQUEST_ENABLE_BT
import dev.steenbakker.flutter_ble_peripheral.FlutterBlePeripheralManager.Companion.REQUEST_PERMISSION_BT
import dev.steenbakker.flutter_ble_peripheral.callbacks.PeripheralAdvertisingCallback
import dev.steenbakker.flutter_ble_peripheral.callbacks.PeripheralAdvertisingSetCallback
import dev.steenbakker.flutter_ble_peripheral.callbacks.StartResult
import dev.steenbakker.flutter_ble_peripheral.handlers.DataReceivedHandler
import dev.steenbakker.flutter_ble_peripheral.handlers.MtuChangedHandler
import dev.steenbakker.flutter_ble_peripheral.handlers.SubscriptionChangedHandler
import dev.steenbakker.flutter_ble_peripheral.handlers.PeripheralStateChangedHandler
import dev.steenbakker.flutter_ble_peripheral.models.*
import io.flutter.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import java.util.*

/**
 * Flutter plugin entry point for the Flutter BLE Peripheral library.
 *
 * Responsibilities:
 * - Manage the method channel and handle Flutter method calls.
 * - Coordinate Bluetooth LE peripheral operations through [FlutterBlePeripheralManager].
 * - Handle Android runtime permissions and activity results.
 * - Interface with Flutter handlers for state changes, data received, and MTU changes.
 */
class FlutterBlePeripheralPlugin :
    FlutterPlugin,
    MethodChannel.MethodCallHandler,
    ActivityAware,
    PluginRegistry.RequestPermissionsResultListener,
    PluginRegistry.ActivityResultListener {

    /** Tag for logging purposes. */
    private val tag: String = "flutter_ble_peripheral"

    private companion object {
        /**
         * How long a start waits for Android to report the advertisement started.
         *
         * Android normally answers within tens of milliseconds, but a wedged stack
         * may never answer, which would leave the start awaited in Dart forever.
         */
        const val START_TIMEOUT_MS = 3000L
    }

    /** Method channel used for communication with Flutter. */
    private lateinit var methodChannel: MethodChannel

    /** Handler for broadcasting peripheral state changes to Flutter. */
    private lateinit var peripheralStateChangedHandler: PeripheralStateChangedHandler

    /** Handler for broadcasting received data from centrals to Flutter. */
    private lateinit var dataReceivedHandler: DataReceivedHandler

    /** Handler for broadcasting MTU changes to Flutter. */
    private lateinit var mtuChangedHandler: MtuChangedHandler

    /** Handler for broadcasting TX subscription changes to Flutter. */
    private lateinit var subscriptionChangedHandler: SubscriptionChangedHandler

    /** BLE manager responsible for low-level Bluetooth peripheral operations. */
    private var flutterBlePeripheralManager: FlutterBlePeripheralManager? = null

    /** Plugin context (application context). */
    private var context: Context? = null

    /** Current activity binding, needed for permissions and settings. */
    private var activityBinding: ActivityPluginBinding? = null

    /** Lifecycle callbacks used to refresh the state when the app returns to the foreground. */
    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null

    /** Receiver for Bluetooth adapter state changes. */
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                onBluetoothStateChanged(state)
            }
        }
    }

    private fun onBluetoothStateChanged(state: Int) {
        // Android ends advertising and the GATT server when the adapter turns off
        // and does not resume them, so both are forgotten and a new start begins cleanly.
        if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
            waitingStart()?.success(PeripheralBluetoothState.TurnedOff.ordinal)
            advertisingCallback = null
            advertisingSetCallback = null
            flutterBlePeripheralManager?.closeGattServer()
        }
        val peripheralState = when (state) {
            BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF ->
                PeripheralState.poweredOff

            BluetoothAdapter.STATE_ON -> currentEnabledState()

            // Don't update during transition.
            else -> return
        }
        peripheralStateChangedHandler.publish(peripheralState)
    }

    /** State to report while the adapter is on, based on the granted permissions. */
    private fun currentEnabledState(): PeripheralState {
        val hasPermissions = context?.let {
            flutterBlePeripheralManager?.hasRequiredPermissions(it)
        } ?: false
        return if (hasPermissions) PeripheralState.idle
        else PeripheralState.unauthorized
    }

    /** State derived from the adapter and the granted permissions alone. */
    private fun availabilityState(): PeripheralState {
        val isBluetoothEnabled = flutterBlePeripheralManager?.isBluetoothEnabled() ?: false
        return if (isBluetoothEnabled) currentEnabledState()
        else PeripheralState.poweredOff
    }

    /** Whether an advertisement started by this plugin is on air. */
    private fun isOnAir(): Boolean =
        advertisingCallback?.onAir == true || advertisingSetCallback?.onAir == true

    /**
     * Move off advertising when nothing is on air any more, such as after a
     * start that failed once the advertisement it replaced was already stopped.
     */
    private fun publishIfOffAir() {
        if (peripheralStateChangedHandler.state == PeripheralState.advertising && !isOnAir()) {
            peripheralStateChangedHandler.publish(availabilityState())
        }
    }

    /**
     * Publish the state derived from the adapter and the granted permissions.
     *
     * Idle only means Bluetooth is usable, so it does not replace advertising
     * or connected; the advertisement and the centrals are still there.
     */
    private fun publishCurrentState() {
        val state = availabilityState()
        val current = peripheralStateChangedHandler.state
        if (state == PeripheralState.idle &&
            (current == PeripheralState.advertising || current == PeripheralState.connected)
        ) return
        peripheralStateChangedHandler.publish(state)
    }

    override fun onAttachedToEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        methodChannel = MethodChannel(flutterPluginBinding.binaryMessenger, "dev.steenbakker.flutter_ble_peripheral/ble_state")
        methodChannel.setMethodCallHandler(this)

        context = flutterPluginBinding.applicationContext
        peripheralStateChangedHandler = PeripheralStateChangedHandler(flutterPluginBinding)
        dataReceivedHandler = DataReceivedHandler(flutterPluginBinding)
        mtuChangedHandler = MtuChangedHandler(flutterPluginBinding)
        subscriptionChangedHandler = SubscriptionChangedHandler(flutterPluginBinding)
        flutterBlePeripheralManager = FlutterBlePeripheralManager(
            flutterPluginBinding.applicationContext,
            peripheralStateChangedHandler,
            dataReceivedHandler,
            mtuChangedHandler,
            subscriptionChangedHandler
        )
        flutterBlePeripheralManager?.stateWithoutCentrals = {
            if (isOnAir()) PeripheralState.advertising else availabilityState()
        }

        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context?.registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context?.registerReceiver(bluetoothStateReceiver, filter)
        }

        publishCurrentState()
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        try {
            context?.unregisterReceiver(bluetoothStateReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver was not registered.
        }

        // Nothing could stop them once the manager is gone: the advertisement would
        // stay on air and the GATT server would keep serving with no engine behind it.
        stopPreviousAdvertisement()
        flutterBlePeripheralManager?.closeGattServer()

        methodChannel.setMethodCallHandler(null)
        flutterBlePeripheralManager = null
        context = null
    }
    
    /**
     * Handles all incoming method calls from Flutter.
     */
    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        if (flutterBlePeripheralManager == null || context == null) {
            result.error("Not initialized", "FlutterBlePeripheral is not correctly initialized", null)
            return
        }

        when (call.method) {
            "start" -> handleStart(call, result)
            "stop" -> handleStop(result)
            "isSupported" -> handleIsSupported(result)
            "enableBluetooth" -> handleEnableBluetooth(call, result)
            "requestPermission" -> handleRequestPermission(result)
            "hasPermission" -> handleHasPermission(result)
            "openAppSettings" -> handleOpenAppSettings(result)
            "openBluetoothSettings" -> handleOpenBluetoothSettings(result)
            "isAdvertising" -> handleIsAdvertising(result)
            "isConnected" -> handleIsConnected(result)
            "isSubscribed" -> handleIsSubscribed(call, result)
            "isBluetoothOn" -> handleIsBluetoothOn(result)
            "sendData" -> handleSendData(call, result)
            else -> handleNotImplemented(result)
        }
    }

    private fun handleStart(call: MethodCall, result: MethodChannel.Result) {
        if (flutterBlePeripheralManager == null) {
            safeResult(result) { result.success(PeripheralBluetoothState.Unsupported.ordinal) }
            return
        }

        val manager = flutterBlePeripheralManager!!
        val onReady = { startPeripheral(call, result) }
        val onError = { state: PeripheralBluetoothState ->
            safeResult(result) { result.success(state.ordinal) }
        }

        // Without an activity nothing can be asked of the user, but advertising
        // and the GATT server do not need one, so a service whose permissions are
        // already granted starts rather than being turned away.
        if (activityBinding == null) {
            manager.ensureBluetoothReady(context!!, onReady, onError)
        } else {
            manager.ensureBluetoothReady({ activityBinding?.activity }, onReady, onError)
        }
    }

    /**
     * Parses a service uuid from Dart into a [UUID].
     *
     * Accepts the 16 bit ("A1B2"), 32 bit ("A1B2C3D4") and 128 bit forms, like CBUUID
     * does on Apple platforms. Short forms are expanded onto the Bluetooth Base UUID;
     * Android re-encodes those as compact 16 or 32 bit uuid lists on air.
     */
    private fun parseServiceUuid(value: String): UUID {
        val hex = value.replace("-", "")
        return when (hex.length) {
            4 -> UUID.fromString("0000$hex-0000-1000-8000-00805F9B34FB")
            8 -> UUID.fromString("$hex-0000-1000-8000-00805F9B34FB")
            32 -> UUID.fromString(
                    "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                            "${hex.substring(16, 20)}-${hex.substring(20)}"
            )
            else -> throw IllegalArgumentException("Invalid service uuid: $value")
        }
    }

    /**
     * Adds the service uuids under [prefix] to [builder].
     *
     * When the plural `serviceUuids` is set, the singular `serviceUuid` is not used,
     * matching AdvertiseData.serviceUuids and the Apple implementation.
     */
    private fun addServiceUuids(builder: AdvertiseData.Builder, arguments: Map<*, *>, prefix: String = "") {
        val uuids = arguments["${prefix}serviceUuids"] as List<*>?
        if (!uuids.isNullOrEmpty()) {
            uuids.forEach { value ->
                (value as? String)?.let { builder.addServiceUuid(ParcelUuid(parseServiceUuid(it))) }
            }
        } else {
            (arguments["${prefix}serviceUuid"] as? String)?.let {
                builder.addServiceUuid(ParcelUuid(parseServiceUuid(it)))
            }
        }
    }

    /**
     * Reads a byte payload sent from Dart.
     *
     * The standard method codec only keeps a typed byte array for a `Uint8List`;
     * a `List<int>` arrives as a list of boxed ints, so both have to be accepted.
     */
    private fun readBytes(value: Any?): ByteArray? = when (value) {
        null -> null
        is ByteArray -> value
        is List<*> -> ByteArray(value.size) { (value[it] as Number).toByte() }
        else -> throw IllegalArgumentException("Expected a byte payload, got $value")
    }

    /** Adds the manufacturer data under [prefix] to [builder]. */
    private fun addManufacturerData(builder: AdvertiseData.Builder, arguments: Map<*, *>, prefix: String = "") {
        readBytes(arguments["${prefix}manufacturerData"])?.let { bytes ->
            val id = (arguments["${prefix}manufacturerId"] as Number?)?.toInt()
                    ?: throw IllegalArgumentException("${prefix}manufacturerData needs a ${prefix}manufacturerId")
            builder.addManufacturerData(id, bytes)
        }
    }

    /**
     * The GATT service Dart asked for, or null to advertise without one.
     *
     * The characteristic uuids always come from Dart. They are the contract
     * between the peripheral and the central, so they must never be derived
     * from the service uuid.
     */
    private fun readGattService(arguments: Map<*, *>): GattServiceRequest? {
        val serviceUuid = arguments["gattServiceUuid"] as? String ?: return null
        val characteristics = arguments["gattCharacteristics"] as? List<*>
                ?: throw IllegalArgumentException("gattServiceUuid needs gattCharacteristics")
        val parsed = characteristics.map { entry ->
            val map = entry as? Map<*, *>
                    ?: throw IllegalArgumentException("A gatt characteristic must be a map")
            GattCharacteristicRequest(
                    uuid = parseServiceUuid(
                            map["uuid"] as? String
                                    ?: throw IllegalArgumentException("A gatt characteristic needs a uuid")
                    ),
                    properties = map["properties"] as? Int ?: 0,
            )
        }
        if (parsed.isEmpty()) {
            throw IllegalArgumentException("gattServiceUuid needs at least one characteristic")
        }
        return GattServiceRequest(parseServiceUuid(serviceUuid), parsed)
    }

    /** Adds the service data under [prefix] to [builder]. */
    private fun addServiceData(builder: AdvertiseData.Builder, arguments: Map<*, *>, prefix: String = "") {
        readBytes(arguments["${prefix}serviceData"])?.let { bytes ->
            val uuid = arguments["${prefix}serviceDataUuid"] as String?
                    ?: throw IllegalArgumentException("${prefix}serviceData needs a ${prefix}serviceDataUuid")
            builder.addServiceData(ParcelUuid(parseServiceUuid(uuid)), bytes)
        }
    }

    /** Whether Dart sent anything worth putting in the advertisement under [prefix]. */
    private fun hasAdvertiseData(arguments: Map<*, *>, prefix: String): Boolean =
            arguments["${prefix}manufacturerData"] != null ||
                    arguments["${prefix}serviceData"] != null ||
                    arguments["${prefix}serviceUuid"] != null ||
                    !(arguments["${prefix}serviceUuids"] as List<*>?).isNullOrEmpty() ||
                    arguments["${prefix}serviceSolicitationUuid"] != null ||
                    arguments["${prefix}includeDeviceName"] == true

    private fun startPeripheral(call: MethodCall, result: MethodChannel.Result) {
        val startResult = StartResult(result)
        // Also reached from the permission and enable dialog callbacks, where a
        // throw would not come back to Dart as an error but take the app down.
        try {
            startAdvertising(call, startResult)
        } catch (e: BluetoothOffException) {
            startResult.success(PeripheralBluetoothState.TurnedOff.ordinal)
            publishIfOffAir()
        } catch (e: Exception) {
            startResult.error("startAdvertising", e.message, null)
            publishIfOffAir()
        }
    }

    /**
     * Replace the running advertisement, if any.
     *
     * Only the advertisement: the GATT server and its connected centrals stay.
     * Left running, it would hold one of the controller's few advertising slots
     * until starts fail with ADVERTISE_FAILED_TOO_MANY_ADVERTISERS.
     *
     * A start still waiting on Android is answered as ready, since the start that
     * replaces it answers its own caller. Stopped, Android would never report it.
     */
    private fun stopPreviousAdvertisement() {
        waitingStart()?.superseded()
        advertisingCallback?.let { flutterBlePeripheralManager?.stopAdvertisement(it) }
        advertisingCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            advertisingSetCallback?.let { flutterBlePeripheralManager?.stopAdvertisementSet(it) }
        }
        advertisingSetCallback = null
    }

    /** The start of the running advertisement; answering it again does nothing. */
    private fun waitingStart(): StartResult? =
            advertisingCallback?.result ?: advertisingSetCallback?.result

    private fun startAdvertising(call: MethodCall, startResult: StartResult) {

        if (call.arguments !is Map<*, *>) {
            throw IllegalArgumentException("Arguments are not a map! " + call.arguments)
        }

        val arguments = call.arguments as Map<*, *>
        // Read before the running advertisement is stopped, so a request that
        // cannot be served leaves it alone.
        val gattService = readGattService(arguments)

        // First build main advertise data.
        val advertiseData: AdvertiseData.Builder = AdvertiseData.Builder()
        addManufacturerData(advertiseData, arguments)
        addServiceData(advertiseData, arguments)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            (arguments["serviceSolicitationUuid"] as String?)?.let { advertiseData.addServiceSolicitationUuid(
                    ParcelUuid(parseServiceUuid(it))) }

        addServiceUuids(advertiseData, arguments)
        //TODO: addTransportDiscoveryData
        (arguments["includeDeviceName"] as Boolean?)?.let { advertiseData.setIncludeDeviceName(it) }
        (arguments["includeTxPowerLevel"] as Boolean?)?.let {
            advertiseData.setIncludeTxPowerLevel(it)
        }

        // Build advertise response data if provided
        var advertiseResponseData: AdvertiseData.Builder? = null
        if (hasAdvertiseData(arguments, "response")) {
            advertiseResponseData = AdvertiseData.Builder()
            addManufacturerData(advertiseResponseData, arguments, "response")
            addServiceData(advertiseResponseData, arguments, "response")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                (arguments["responseserviceSolicitationUuid"] as String?)?.let { advertiseResponseData.addServiceSolicitationUuid(
                        ParcelUuid(parseServiceUuid(it))) }

            addServiceUuids(advertiseResponseData, arguments, "response")
            //TODO: addTransportDiscoveryData
            (arguments["responseincludeDeviceName"] as Boolean?)?.let { advertiseResponseData.setIncludeDeviceName(it) }
            (arguments["responseincludeTxPowerLevel"] as Boolean?)?.let {
                advertiseResponseData.setIncludeTxPowerLevel(it)
            }
        }

        if (gattService != null) startResult.awaitService()

        // Check if we should use the advertiseSet method instead of advertise
        if (arguments["advertiseSet"] as Boolean? == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {


            val advertiseSettingsSet: AdvertisingSetParameters.Builder = AdvertisingSetParameters.Builder()
            (arguments["setanonymous"] as Boolean?)?.let { advertiseSettingsSet.setAnonymous(it) }
            (arguments["setconnectable"] as Boolean?)?.let { advertiseSettingsSet.setConnectable(it) }
            (arguments["setincludeTxPowerLevel"] as Boolean?)?.let { advertiseSettingsSet.setIncludeTxPower(it) }
            (arguments["setinterval"] as Int?)?.let { advertiseSettingsSet.setInterval(it) }
            (arguments["setlegacyMode"] as Boolean?)?.let { advertiseSettingsSet.setLegacyMode(it) }
            (arguments["setprimaryPhy"] as Int?)?.let { advertiseSettingsSet.setPrimaryPhy(it) }
            (arguments["setscannable"] as Boolean?)?.let { advertiseSettingsSet.setScannable(it) }
            (arguments["setsecondaryPhy"] as Int?)?.let { advertiseSettingsSet.setSecondaryPhy(it) }
            (arguments["settxPowerLevel"] as Int?)?.let { advertiseSettingsSet.setTxPowerLevel(it) }
            if (gattService != null) {
                val legacy = arguments["setlegacyMode"] == true
                // Android rejects an extended advertisement that is connectable and also
                // anonymous or scannable, and without scanning a scan response is never seen.
                if (!legacy && arguments["setanonymous"] == true) {
                    throw IllegalArgumentException(
                        "An extended advertisement with a GATT service has to be connectable, so it cannot be anonymous")
                }
                if (!legacy && advertiseResponseData != null) {
                    throw IllegalArgumentException(
                        "An extended advertisement with a GATT service cannot be scannable, so it cannot carry a scan response; put that data in the advertisement itself")
                }
                // The Dart parameters default to non-connectable, which would leave the
                // GATT service unreachable.
                if (arguments["setconnectable"] != true) {
                    Log.i(tag, "Advertising connectable, since a GATT service is only reachable that way")
                    advertiseSettingsSet.setConnectable(true)
                }
                if (legacy) {
                    // A connectable legacy advertisement has to be scannable as well.
                    advertiseSettingsSet.setScannable(true)
                } else if (arguments["setscannable"] == true) {
                    Log.i(tag, "Advertising not scannable, since an extended advertisement cannot be both connectable and scannable")
                    advertiseSettingsSet.setScannable(false)
                }
            }

            var periodicAdvertiseData: AdvertiseData.Builder? = null
            var periodicAdvertiseDataSettings: PeriodicAdvertisingParameters.Builder? = null
            if (hasAdvertiseData(arguments, "periodic")) {
                periodicAdvertiseData = AdvertiseData.Builder()
                periodicAdvertiseDataSettings = PeriodicAdvertisingParameters.Builder()

                addManufacturerData(periodicAdvertiseData, arguments, "periodic")
                addServiceData(periodicAdvertiseData, arguments, "periodic")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    (arguments["periodicserviceSolicitationUuid"] as String?)?.let {
                        periodicAdvertiseData.addServiceSolicitationUuid(
                                ParcelUuid(parseServiceUuid(it))
                        )
                    }

                addServiceUuids(periodicAdvertiseData, arguments, "periodic")
                //TODO: addTransportDiscoveryData
                (arguments["periodicincludeDeviceName"] as Boolean?)?.let {
                    periodicAdvertiseData.setIncludeDeviceName(
                        it
                    )
                }
                (arguments["periodicincludeTxPowerLevel"] as Boolean?)?.let {
                    periodicAdvertiseData.setIncludeTxPowerLevel(it)
                }

                (arguments["periodicsettingsincludeTxPowerLevel"] as Boolean?)?.let {
                    periodicAdvertiseDataSettings.setIncludeTxPower(it)
                }

                (arguments["periodicsettingsinterval"] as Int?)?.let {
                    periodicAdvertiseDataSettings.setInterval(it)
                }

            }

            var maxExtendedAdvertisingEvents = 0
            var duration = 0
            (arguments["setmaxExtendedAdvertisingEvents"] as Int?)?.let { maxExtendedAdvertisingEvents = it }
            (arguments["setduration"] as Int?)?.let { duration = it }

            stopPreviousAdvertisement()
            val callback = PeripheralAdvertisingSetCallback(startResult, peripheralStateChangedHandler)

            flutterBlePeripheralManager!!.startSet(advertiseData.build(), advertiseSettingsSet.build(), advertiseResponseData?.build(), periodicAdvertiseData?.build(), periodicAdvertiseDataSettings?.build(),
                maxExtendedAdvertisingEvents, duration, callback, gattService) { error ->
                if (error == null) {
                    startResult.serviceAdded()
                } else {
                    startResult.error("addService", error, null)
                    flutterBlePeripheralManager?.stopAdvertisementSet(callback)
                    if (advertisingSetCallback === callback) {
                        advertisingSetCallback = null
                        peripheralStateChangedHandler.publish(PeripheralState.idle)
                    }
                }
            }
            advertisingSetCallback = callback
            // A set Android reports late must not keep advertising unseen.
            startResult.timeoutAfter(START_TIMEOUT_MS) {
                flutterBlePeripheralManager?.stopAdvertisementSet(callback)
                if (advertisingSetCallback === callback) advertisingSetCallback = null
                publishIfOffAir()
            }
        } else {
            // Setup the advertiseSettings
            val advertiseSettings: AdvertiseSettings.Builder = AdvertiseSettings.Builder()

            (arguments["advertiseMode"] as Int?)?.let { advertiseSettings.setAdvertiseMode(it) }
            (arguments["connectable"] as Boolean?)?.let { advertiseSettings.setConnectable(it) }
            (arguments["timeout"] as Int?)?.let { advertiseSettings.setTimeout(it) }
            (arguments["txPowerLevel"] as Int?)?.let { advertiseSettings.setTxPowerLevel(it) }
            // The Dart settings default to non-connectable, which would leave the
            // GATT service unreachable.
            if (gattService != null && arguments["connectable"] == false) {
                Log.i(tag, "Advertising connectable, since a GATT service is only reachable that way")
                advertiseSettings.setConnectable(true)
            }

            stopPreviousAdvertisement()
            val callback = PeripheralAdvertisingCallback(startResult, peripheralStateChangedHandler)

            flutterBlePeripheralManager!!.start(advertiseData.build(), advertiseSettings.build(), advertiseResponseData?.build(), callback, gattService) { error ->
                if (error == null) {
                    startResult.serviceAdded()
                } else {
                    startResult.error("addService", error, null)
                    flutterBlePeripheralManager?.stopAdvertisement(callback)
                    if (advertisingCallback === callback) {
                        advertisingCallback = null
                        peripheralStateChangedHandler.publish(PeripheralState.idle)
                    }
                }
            }
            advertisingCallback = callback
            startResult.timeoutAfter(START_TIMEOUT_MS) {
                flutterBlePeripheralManager?.stopAdvertisement(callback)
                if (advertisingCallback === callback) advertisingCallback = null
                publishIfOffAir()
            }
            // Android ends a legacy advertisement when its timeout runs out without
            // calling back, so the state is moved on here.
            (arguments["timeout"] as Int?)?.takeIf { it > 0 }?.let { timeout ->
                Handler(Looper.getMainLooper()).postDelayed({
                    if (advertisingCallback !== callback) return@postDelayed
                    advertisingCallback = null
                    if (peripheralStateChangedHandler.state == PeripheralState.advertising) {
                        peripheralStateChangedHandler.publish(PeripheralState.idle)
                    }
                }, timeout.toLong())
            }
        }
    }

    /**
     * Stop BLE scan if running.
     */
    private fun handleStop(result: MethodChannel.Result) {
        waitingStart()?.error("start_cancelled", "Stopped before the advertisement started", null)
        stopPreviousAdvertisement()
        flutterBlePeripheralManager?.closeGattServer()

        // stopAdvertising does not call back, so nothing else reports the stop and
        // the state would sit on advertising, the way the Apple side publishes it.
        // Idle only when Bluetooth is still on and permitted.
        peripheralStateChangedHandler.publish(availabilityState())

        safeResult(result) {
            result.success(PeripheralBluetoothState.Ready.ordinal)
        }
    }

    /**
     * Whether the device can advertise over BLE.
     *
     * The chipset only answers isMultipleAdvertisementSupported while the adapter
     * is on, and reports false while it is off, so with Bluetooth off the answer
     * rests on the BLE feature alone rather than calling the device unsupported.
     */
    private fun handleIsSupported(result: MethodChannel.Result) {
        val hasBle = context?.packageManager?.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) == true
        val adapter = flutterBlePeripheralManager?.mBluetoothManager?.adapter
        val isSupported = hasBle && adapter != null &&
                (!adapter.isEnabled || adapter.isMultipleAdvertisementSupported)
        safeResult(result) {
            result.success(isSupported)
        }
    }

    private fun handleIsAdvertising(result: MethodChannel.Result) {
        safeResult(result) {
            // A central connecting does not end the advertisement, so both states
            // mean the advertiser is still running.
            val state = peripheralStateChangedHandler.state
            result.success(
                state == PeripheralState.advertising || state == PeripheralState.connected
            )
        }
    }

    private fun handleIsSubscribed(call: MethodCall, result: MethodChannel.Result) {
        val manager = flutterBlePeripheralManager
        // A uuid asks about one characteristic; without one the answer covers
        // every characteristic that can notify. A malformed uuid names nothing
        // served, so it is not subscribed to.
        val named = call.arguments as? String
        val uuid = named?.let { runCatching { parseServiceUuid(it) }.getOrNull() }
        val isSubscribed = when {
            manager == null -> false
            named != null -> uuid != null && manager.hasSubscribedDevices(uuid)
            else -> manager.hasSubscribedDevices()
        }
        safeResult(result) {
            Log.i(tag, "Is a central subscribed: $isSubscribed")
            result.success(isSubscribed)
        }
    }

    private fun handleIsConnected(result: MethodChannel.Result) {
        val isConnected = flutterBlePeripheralManager?.hasConnectedDevices() ?: false
        safeResult(result) {
            Log.i(tag, "Is BLE connected: $isConnected")
            result.success(isConnected)
        }
    }
    
    private fun handleIsBluetoothOn(result: MethodChannel.Result) {
        safeResult(result) {
            result.success(flutterBlePeripheralManager?.isBluetoothEnabled() ?: false)
        }
    }

    /**
     * Request enabling Bluetooth.
     *
     * @param call Flutter method call with `shouldAsk` argument
     * @param result Method channel result callback
     */
    private fun handleEnableBluetooth(call: MethodCall, result: MethodChannel.Result) {
        if (activityBinding == null) {
            // Nothing can be asked without an activity; below Tiramisu the adapter
            // can still be turned on without asking.
            safeResult(result) {
                result.success(flutterBlePeripheralManager?.enableBluetooth() ?: false)
            }
            return
        }

        val shouldAsk = call.arguments as Boolean
        if (!flutterBlePeripheralManager!!.isBluetoothEnabled()) {
            if (shouldAsk) {
                flutterBlePeripheralManager!!.enableBluetooth(activityBinding!!.activity) { bluetoothEnabled ->
                    safeResult(result) {
                        result.success(bluetoothEnabled)
                    }
                }
                return
            }
            // Android 13 turned BluetoothAdapter.enable() into a no-op, so without
            // asking nothing turns the adapter on.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                safeResult(result) { result.success(false) }
                return
            }
            flutterBlePeripheralManager!!.enableBluetooth(activityBinding!!.activity, null)
        }

        safeResult(result) {
            result.success(true)
        }
    }

    /**
     * Request runtime Bluetooth permissions.
     */
    private fun handleRequestPermission(result: MethodChannel.Result) {
        val activity = activityBinding?.activity
        if (activity == null) {
            // A service cannot prompt, so the current state is the answer, which is
            // what the Apple side does as well.
            safeResult(result) { result.success(currentPermissionState().ordinal) }
            return
        }

        val state = flutterBlePeripheralManager!!.requestPermission(activity) { state ->
            safeResult(result) {
                result.success(state.ordinal)
            }
        }

        // If already granted, return immediately
        if (state != null) {
            safeResult(result) {
                result.success(state.ordinal)
            }
        }
    }
    
    /**
     * Check if Bluetooth permissions are granted.
     */
    private fun handleHasPermission(result: MethodChannel.Result) {
        val activity = activityBinding?.activity
        if (activity == null) {
            safeResult(result) { result.success(currentPermissionState().ordinal) }
            return
        }

        val permission = flutterBlePeripheralManager!!
            .requestPermission(activity, null)!!
            .ordinal
        safeResult(result) {
            result.success(permission)
        }
    }

    /**
     * The permission state as far as it can be told without an activity.
     *
     * `getMissingPermissions` needs one for its rationale check, so from a service
     * this is the granted-or-not answer, with no way to tell a first refusal from
     * a permanent one.
     */
    private fun currentPermissionState(): PeripheralBluetoothState {
        val manager = flutterBlePeripheralManager
        val appContext = context
        if (manager == null || appContext == null) return PeripheralBluetoothState.Unsupported
        return if (manager.hasRequiredPermissions(appContext)) {
            PeripheralBluetoothState.Granted
        } else {
            PeripheralBluetoothState.Denied
        }
    }

    /**
     * Open system app settings for this application.
     */
    private fun handleOpenAppSettings(result: MethodChannel.Result) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context!!.packageName, null)
        )
        startSettingsActivity(intent)
        safeResult(result) {
            result.success(null)
        }
    }

    /**
     * Opens a settings page, from the activity where there is one.
     *
     * An intent started from the application context rather than an activity needs
     * NEW_TASK, and Android throws instead of launching without it.
     */
    private fun startSettingsActivity(intent: Intent) {
        val activity = activityBinding?.activity
        if (activity != null) {
            activity.startActivity(intent)
            return
        }
        context?.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /**
     * Open system Bluetooth settings.
     */
    private fun handleOpenBluetoothSettings(result: MethodChannel.Result) {
        startSettingsActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        safeResult(result) {
            result.success(null)
        }
    }

    /**
     * Handle unsupported or unknown method calls.
     */
    private fun handleNotImplemented(result: MethodChannel.Result) {
        safeResult(result) {
            result.notImplemented()
        }
    }
    
    /** Active advertising set callback, used for Android O+ advertising. */
    private var advertisingSetCallback: PeripheralAdvertisingSetCallback? = null

    /** Active advertising callback, used for legacy advertising. */
    private var advertisingCallback: PeripheralAdvertisingCallback? = null
    
    private fun handleSendData(call: MethodCall, result: MethodChannel.Result) {
        safeResult(result) {
            val arguments = call.arguments as? Map<*, *>
            val data = arguments?.get("data") as? ByteArray
            if (data == null) {
                Log.e(tag, "Send data error: no data byte array in the arguments")
                result.error("INVALID_ARGUMENT", "Data must be a ByteArray", null)
                return@safeResult
            }

            if (flutterBlePeripheralManager == null) {
                Log.e(tag, "Send data error: manager is null")
                result.error("NOT_INITIALIZED", "FlutterBlePeripheralManager is not initialized", null)
                return@safeResult
            }

            val uuid = (arguments["characteristicUuid"] as? String)?.let { named ->
                try {
                    parseServiceUuid(named)
                } catch (e: IllegalArgumentException) {
                    result.error("INVALID_ARGUMENT", "$named is not a characteristic uuid", null)
                    return@safeResult
                }
            }

            Log.i(tag, "Trying to send ${data.size} bytes")
            when (flutterBlePeripheralManager!!.sendData(data, uuid)) {
                SendResult.Sent -> {
                    Log.i(tag, "Data sent successfully")
                    result.success(null)
                }

                SendResult.NoServer -> result.error(
                        "NOT_INITIALIZED", "No GATT server is running", null)

                SendResult.UnknownCharacteristic -> result.error(
                        "SEND_FAILED",
                        "The GATT service does not notify on that characteristic",
                        null)

                SendResult.AmbiguousCharacteristic -> result.error(
                        "SEND_FAILED",
                        "The GATT service has several notifying characteristics; name one",
                        null)

                SendResult.TooLarge -> result.error(
                        "SEND_FAILED",
                        "The data is longer than the MTU of a subscribed central allows",
                        null)

                SendResult.NotSubscribed -> result.error(
                        "SEND_FAILED",
                        "No central is subscribed to that characteristic",
                        null)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ): Boolean {
        if (requestCode == REQUEST_PERMISSION_BT) {
            val activity = activityBinding!!.activity

            // Empty when the request was interrupted, which grants nothing.
            var hasAllPermissions = permissions.isNotEmpty()
            var shouldShowRationale = false

            for (i in permissions.indices) {
                val grantResult = grantResults[i]
                val permission = permissions[i]
                if (grantResult == PackageManager.PERMISSION_DENIED) {
                    hasAllPermissions = false
                    if (ActivityCompat.shouldShowRequestPermissionRationale(
                            activity,
                            permission
                        )
                    ) {
                        shouldShowRationale = true
                    }
                }
            }

            val resultState = when {
                hasAllPermissions -> {
                    flutterBlePeripheralManager?.setPermissionGranted(activity, true)
                    PeripheralBluetoothState.Granted
                }
                shouldShowRationale -> {
                    flutterBlePeripheralManager?.setPermissionGranted(activity, false)
                    PeripheralBluetoothState.Denied
                }
                else -> {
                    flutterBlePeripheralManager?.setPermissionGranted(activity, false)
                    PeripheralBluetoothState.PermanentlyDenied
                }
            }

            flutterBlePeripheralManager?.completePermissionRequest(resultState)

            publishCurrentState()
        }
        return true
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        binding.addRequestPermissionsResultListener(this)
        binding.addActivityResultListener(this)
        activityBinding = binding

        // Detect when the app resumes, so revoked permissions are picked up.
        lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (activity == binding.activity) publishCurrentState()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        binding.activity.application.registerActivityLifecycleCallbacks(lifecycleCallbacks)
    }

    override fun onDetachedFromActivityForConfigChanges() {
        // The permission and enable dialogs outlive the configuration change and
        // answer the recreated activity, so their callers keep waiting.
        releaseActivity()
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        onAttachedToActivity(binding)
    }

    override fun onDetachedFromActivity() {
        releaseActivity()
        flutterBlePeripheralManager?.completePermissionRequest(PeripheralBluetoothState.Denied)
        flutterBlePeripheralManager?.completeEnableRequest(false)
    }

    private fun releaseActivity() {
        lifecycleCallbacks?.let {
            activityBinding?.activity?.application?.unregisterActivityLifecycleCallbacks(it)
        }
        lifecycleCallbacks = null
        activityBinding = null
    }

    /**
     * Handle activity result from Bluetooth enable dialog.
     */
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ): Boolean {
        if (requestCode == REQUEST_ENABLE_BT) {
            flutterBlePeripheralManager?.completeEnableRequest(resultCode == Activity.RESULT_OK)
        }
        return true
    }

    /**
     * Safely executes a [Result] callback on the main thread.
     *
     * Catches exceptions and reports them to Flutter.
     *
     * @param result The result callback to send responses to Flutter
     * @param block The action to perform
     */
    private fun safeResult(result: MethodChannel.Result, block: () -> Unit) {
        Handler(Looper.getMainLooper()).post {
            try {
                block()
            } catch (e: Exception) {
                result.error("UNEXPECTED_ERROR", e.message, null)
            }
        }
    }
}