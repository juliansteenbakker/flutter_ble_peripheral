/*
 * Copyright (c) 2022. Julian Steenbakker.
 * All rights reserved. Use of this source code is governed by a
 * BSD-style license that can be found in the LICENSE file.
 */

import 'dart:async';
import 'dart:io';
// Uint8List is part of the public API here, so it is imported explicitly
// rather than relying on it leaking in through flutter/services.dart.
// ignore: unnecessary_import
import 'dart:typed_data';

import 'package:flutter/services.dart';
import 'package:flutter_ble_peripheral/src/core/enums/peripheral_bluetooth_state.dart';
import 'package:flutter_ble_peripheral/src/core/enums/peripheral_state.dart';
import 'package:flutter_ble_peripheral/src/core/models/advertise_data_core.dart';
import 'package:flutter_ble_peripheral/src/core/models/gatt_server_settings.dart';
import 'package:flutter_ble_peripheral/src/core/models/gatt_write.dart';
import 'package:flutter_ble_peripheral/src/platform/android/models/android_advertise_data.dart';
import 'package:flutter_ble_peripheral/src/platform/android/models/android_advertise_settings.dart';
import 'package:flutter_ble_peripheral/src/platform/darwin/models/darwin_advertise_settings.dart';
import 'package:flutter_ble_peripheral/src/platform/windows/models/windows_advertise_settings.dart';

/// Advertises this device as a BLE peripheral, and serves the GATT service
/// that connected centrals read from and write to.
class FlutterBlePeripheral {
  /// Returns the singleton instance.
  factory FlutterBlePeripheral() {
    return _instance;
  }

  FlutterBlePeripheral._internal();

  /// Singleton instance
  static final FlutterBlePeripheral _instance =
      FlutterBlePeripheral._internal();

  /// Method Channel used to communicate state with
  static const MethodChannel _methodChannel = MethodChannel(
    'dev.steenbakker.flutter_ble_peripheral/ble_state',
  );

  /// Event Channel for MTU state
  final EventChannel _mtuChangedEventChannel = const EventChannel(
    'dev.steenbakker.flutter_ble_peripheral/ble_mtu_changed',
  );

  /// Event Channel used to changed state
  final EventChannel _stateChangedEventChannel = const EventChannel(
    'dev.steenbakker.flutter_ble_peripheral/ble_state_changed',
  );

  /// Event Channel used to receive data
  final EventChannel _dataReceivedEventChannel = const EventChannel(
    'dev.steenbakker.flutter_ble_peripheral/ble_data_received',
  );

  /// Event Channel for TX subscription changes
  final EventChannel _subscriptionChangedEventChannel = const EventChannel(
    'dev.steenbakker.flutter_ble_peripheral/ble_subscription_changed',
  );

  // Each channel is listened to once and shared by its getters, since a
  // second receiveBroadcastStream on the same channel takes over the native
  // handler and starves the first.
  // The MTU is not replayed: it outlives the central it belonged to, and
  // nothing here tells when that one left.
  late final _mtuEvents = _SharedEventStream(
    _mtuChangedEventChannel,
    remember: false,
  );
  late final _stateEvents = _SharedEventStream(_stateChangedEventChannel);
  late final _dataEvents = _SharedEventStream(
    _dataReceivedEventChannel,
    remember: false,
  );
  late final _subscriptionEvents = _SharedEventStream(
    _subscriptionChangedEventChannel,
    keyOf: (dynamic event) => (event as Map)['characteristicUuid'],
  );

  Stream<int>? _mtuState;
  Stream<PeripheralState>? _peripheralState;
  Stream<GattWrite>? _gattWrites;
  Stream<Uint8List>? _dataReceived;
  Stream<GattSubscription>? _characteristicSubscriptions;
  Stream<bool>? _subscriptionChanged;

  /// Start advertising.
  ///
  /// [advertiseData] - Core advertising data. Use [AdvertiseDataCore] for
  /// cross-platform, or platform-specific classes like [AndroidAdvertiseData]
  /// for platform features.
  ///
  /// Platform-specific settings:
  /// - Android: [androidSettings]
  /// - iOS/macOS: [darwinSettings]
  /// - Windows: [windowsSettings]
  ///
  /// Returns [PeripheralBluetoothState.ready] once the advertisement is on air.
  /// On Apple platforms a state such as [PeripheralBluetoothState.turnedOff] is
  /// returned when the radio is not up yet; the advertisement is queued and
  /// starts as soon as it is. A platform that refuses the advertisement
  /// outright throws a [PlatformException] instead.
  ///
  /// On Android it asks for the missing permissions first, and when Bluetooth
  /// is off it shows the system dialog asking to turn it on, answering
  /// [PeripheralBluetoothState.turnedOff] if the user declines. Without an
  /// activity, as in a background service, nothing is asked.
  Future<PeripheralBluetoothState> start({
    required AdvertiseDataCore advertiseData,

    /// Serve a GATT service alongside the advertisement. Leave this null to
    /// advertise only.
    GattServerSettings? gattServer,

    // Platform-specific settings
    AndroidAdvertiseSettings? androidSettings,
    DarwinAdvertiseSettings? darwinSettings,
    WindowsAdvertiseSettings? windowsSettings,
  }) async {
    final parameters = advertiseData.toJson();

    // The bytes are sent raw as well, so the native side can read a byte
    // buffer rather than decoding the converter's int list.
    if (advertiseData.manufacturerData != null) {
      parameters['manufacturerDataBytes'] = advertiseData.manufacturerData;
    }

    if (advertiseData.serviceUuids != null) {
      parameters['serviceUuids'] = advertiseData.serviceUuids;
    }

    if (gattServer != null) {
      final serviceUuid = gattServer.serviceUuid ?? advertiseData.serviceUuid;
      if (serviceUuid == null) {
        throw ArgumentError(
          'A GATT service needs a uuid. Set either '
          'AdvertiseDataCore.serviceUuid or GattServerSettings.serviceUuid.',
        );
      }
      final characteristics = gattServer.effectiveCharacteristics;
      if (characteristics.any((c) => c.properties.isEmpty)) {
        throw ArgumentError(
          'A GATT characteristic needs at least one property.',
        );
      }
      final uuids = characteristics.map((c) => c.uuid.toLowerCase()).toSet();
      if (uuids.length != characteristics.length) {
        throw ArgumentError(
          'A GATT service cannot serve the same characteristic uuid twice.',
        );
      }
      parameters['gattServiceUuid'] = serviceUuid;
      parameters['gattCharacteristics'] =
          characteristics.map((c) => c.toJson()).toList();
    }

    // Android settings
    if (Platform.isAndroid && androidSettings != null) {
      // Automatically set the advertiseSet flag based on which parameters
      // are provided.
      final useExtendedAdvertising =
          androidSettings.advertiseSetParameters != null;
      parameters['advertiseSet'] = useExtendedAdvertising;

      // Legacy advertising settings
      if (androidSettings.advertiseSettings != null) {
        final json = androidSettings.advertiseSettings!.toJson();
        for (final key in json.keys) {
          parameters[key] = json[key];
        }
      }

      // Extended advertising parameters (advertiseSetParameters)
      if (androidSettings.advertiseSetParameters != null) {
        final json = androidSettings.advertiseSetParameters!.toJson();
        for (final key in json.keys) {
          parameters['set$key'] = json[key];
        }
      }

      // Scan response data (advertiseResponseData)
      if (androidSettings.advertiseResponseData != null) {
        final responseData = androidSettings.advertiseResponseData!;
        final json = responseData.toJson();
        for (final key in json.keys) {
          parameters['response$key'] = json[key];
        }

        // Handle manufacturer data bytes separately for response data
        if (responseData.manufacturerData != null) {
          parameters['responsemanufacturerDataBytes'] =
              responseData.manufacturerData;
        }
      }

      // Periodic advertising data
      if (androidSettings.periodicAdvertiseData != null) {
        final periodicData = androidSettings.periodicAdvertiseData!;
        final json = periodicData.toJson();
        for (final key in json.keys) {
          parameters['periodic$key'] = json[key];
        }

        // Handle manufacturer data bytes separately for periodic data
        if (periodicData.manufacturerData != null) {
          parameters['periodicmanufacturerDataBytes'] =
              periodicData.manufacturerData;
        }
      }

      // Periodic advertising settings
      if (androidSettings.periodicAdvertiseSettings != null) {
        final json = androidSettings.periodicAdvertiseSettings!.toJson();
        for (final key in json.keys) {
          parameters['periodicsettings$key'] = json[key];
        }
      }
    }

    // Darwin (iOS/macOS) settings
    if ((Platform.isIOS || Platform.isMacOS) && darwinSettings != null) {
      final darwinJson = darwinSettings.toJson();
      for (final key in darwinJson.keys) {
        parameters['darwin$key'] = darwinJson[key];
      }
    }

    // Windows settings
    if (Platform.isWindows && windowsSettings != null) {
      final windowsJson = windowsSettings.toJson();
      for (final key in windowsJson.keys) {
        parameters['windows$key'] = windowsJson[key];
      }
    }

    final response = await _methodChannel.invokeMethod<int>(
      'start',
      parameters,
    );
    return response == null
        ? PeripheralBluetoothState.unknown
        : PeripheralBluetoothState.values[response];
  }

  /// Stop advertising.
  ///
  /// Returns [PeripheralBluetoothState.ready], since the adapter is free to
  /// advertise again.
  Future<PeripheralBluetoothState> stop() async {
    final response = await _methodChannel.invokeMethod<int>('stop');
    return response == null
        ? PeripheralBluetoothState.unknown
        : PeripheralBluetoothState.values[response];
  }

  /// Returns `true` if advertising or false if not advertising
  ///
  /// A connected central does not end the advertisement, so this stays `true`
  /// while one is attached, unlike [onPeripheralStateChanged], which moves to
  /// [PeripheralState.connected].
  Future<bool> get isAdvertising async {
    return await _methodChannel.invokeMethod<bool>('isAdvertising') ?? false;
  }

  /// Returns `true` if advertising over BLE is supported by this device.
  ///
  /// This reports hardware capability only. It stays `true` when Bluetooth is
  /// off or permission has not been granted yet, which
  /// [PeripheralBluetoothState] and [hasPermission] report instead.
  Future<bool> get isSupported async =>
      await _methodChannel.invokeMethod<bool>('isSupported') ?? false;

  /// Returns `true` while at least one central holds a connection.
  ///
  /// This is not the same as being able to send: a central has to subscribe
  /// before it can be notified, which is what [isSubscribed] reports.
  ///
  /// Only Android answers this exactly. CoreBluetooth never reports a bare
  /// connection, so on iOS and macOS a central becomes visible once it
  /// subscribes, reads or writes. Nor does it report a disconnect, so a
  /// central that only read or wrote stays counted until [stop]. Windows
  /// reports subscribers only, so there this is the same answer as
  /// [isSubscribed].
  Future<bool> get isConnected async =>
      await _methodChannel.invokeMethod<bool>('isConnected') ?? false;

  /// Returns `true` while at least one central is subscribed to any
  /// notifying characteristic, which is the state in which [sendData] can
  /// deliver.
  ///
  /// With a layout of several notifying characteristics, use
  /// [isSubscribedTo] to ask about one of them.
  Future<bool> get isSubscribed async =>
      await _methodChannel.invokeMethod<bool>('isSubscribed') ?? false;

  /// Returns `true` while at least one central is subscribed to the
  /// characteristic [characteristicUuid].
  ///
  /// Answers `false` for a characteristic this service does not serve, or one
  /// that cannot notify.
  Future<bool> isSubscribedTo(String characteristicUuid) async =>
      await _methodChannel.invokeMethod<bool>(
        'isSubscribed',
        characteristicUuid,
      ) ??
      false;

  /// Returns `true` if Bluetooth is turned on.
  ///
  /// On Windows, checks the Bluetooth radio state.
  Future<bool> get isBluetoothOn async =>
      await _methodChannel.invokeMethod<bool>('isBluetoothOn') ?? false;

  /// Send data to the subscribed centrals over the GATT server.
  ///
  /// The payload is queued per central, so back-to-back calls are delivered in
  /// order rather than overwriting each other.
  ///
  /// [characteristicUuid] names which characteristic to notify on. It may be
  /// left out only where the service serves a single notifying characteristic,
  /// which is the case for the default TX and RX pair.
  ///
  /// Throws a [PlatformException] with code `SEND_FAILED` when no central is
  /// subscribed, when the characteristic is not one this service notifies on,
  /// when the service has several notifying characteristics and none was
  /// named, or, on iOS, macOS and Windows, when [data] is longer than a
  /// subscribed central takes in one notification; and `NOT_INITIALIZED` when
  /// no GATT server is running. See [isSubscribed] and [onSubscriptionChanged]
  /// for how to know beforehand.
  ///
  /// On Android it also throws `SEND_FAILED` when [data] is longer than the
  /// smallest MTU of the subscribed centrals minus three bytes, which is 20
  /// bytes until a central negotiates a larger MTU; see [onMtuChanged]. On
  /// Windows it also throws `SEND_FAILED` when a subscribed central did not
  /// take the notification.
  ///
  /// A central that reads the characteristic gets the payload sent last on it.
  Future<void> sendData(Uint8List data, {String? characteristicUuid}) async {
    await _methodChannel.invokeMethod('sendData', <String, dynamic>{
      'data': data,
      'characteristicUuid': characteristicUuid,
    });
  }

  /// Enable Bluetooth programmatically.
  ///
  /// [askUser] ONLY AVAILABLE ON ANDROID SDK < 33 If set to false, it will
  /// enable bluetooth without asking user. On Android 13 and above that is
  /// not possible, so `askUser: false` returns `false` while Bluetooth is off.
  ///
  /// On Windows, this uses the Radio API to turn on Bluetooth. The [askUser]
  /// parameter is ignored on Windows.
  Future<bool> enableBluetooth({bool askUser = true}) async {
    if (Platform.isWindows) {
      return await _methodChannel.invokeMethod<bool>('enableBluetooth') ??
          false;
    }
    if (!Platform.isAndroid) return false;
    return await _methodChannel.invokeMethod<bool>(
          'enableBluetooth',
          askUser,
        ) ??
        false;
  }

  /// Requests the required permissions for BLE advertising.
  ///
  /// On Android, requests Bluetooth permissions. On iOS/macOS, returns current
  /// authorization status (permissions are requested implicitly when
  /// initializing the peripheral manager). On Windows, requests location
  /// permission (required for BLE).
  Future<PeripheralBluetoothState> requestPermission() async {
    if (Platform.isWindows) {
      final granted = await _methodChannel.invokeMethod<bool>(
            'requestLocationPermission',
          ) ??
          false;
      return granted
          ? PeripheralBluetoothState.granted
          : PeripheralBluetoothState.denied;
    }
    final response = await _methodChannel.invokeMethod<int>(
      'requestPermission',
    );
    return response == null
        ? PeripheralBluetoothState.unknown
        : PeripheralBluetoothState.values[response];
  }

  /// Checks if the required permissions for BLE advertising are granted.
  ///
  /// On Android, checks Bluetooth permissions. On iOS/macOS, checks Bluetooth
  /// authorization status. On Windows, checks location permission (required for
  /// BLE).
  Future<PeripheralBluetoothState> hasPermission() async {
    if (Platform.isWindows) {
      final granted =
          await _methodChannel.invokeMethod<bool>('hasLocationPermission') ??
              false;
      return granted
          ? PeripheralBluetoothState.granted
          : PeripheralBluetoothState.denied;
    }
    final response = await _methodChannel.invokeMethod<int>('hasPermission');
    return response == null
        ? PeripheralBluetoothState.unknown
        : PeripheralBluetoothState.values[response];
  }

  /// Opens the system Bluetooth settings.
  Future<void> openBluetoothSettings() async {
    await _methodChannel.invokeMethod('openBluetoothSettings');
  }

  /// Opens this app's settings page.
  Future<void> openAppSettings() async {
    await _methodChannel.invokeMethod('openAppSettings');
  }

  /// Opens the Windows Nearby Sharing settings page.
  ///
  /// This is useful when BLE advertising fails due to Nearby Sharing blocking
  /// the Bluetooth resources (ResourceInUse error). Only works on Windows.
  Future<void> openNearbyShareSettings() async {
    if (!Platform.isWindows) return;
    await _methodChannel.invokeMethod('openNearbyShareSettings');
  }

  /// Checks if Windows Nearby Sharing is enabled.
  ///
  /// Returns `true` if Nearby Sharing is set to "My devices only" or "Everyone
  /// nearby". Returns `false` if it's off or on non-Windows platforms.
  ///
  /// Like Share across devices, Nearby Sharing makes Windows broadcast a
  /// beacon of its own, which takes turns with this plugin's advertisement on
  /// an adapter with a single advertising set. See
  /// [isShareAcrossDevicesEnabled].
  Future<bool> isNearbyShareEnabled() async {
    if (!Platform.isWindows) return false;
    return await _methodChannel.invokeMethod<bool>('isNearbyShareEnabled') ??
        false;
  }

  /// Turns Windows Nearby Sharing on or off.
  ///
  /// This changes a per-user Windows setting, the same one as the switch in
  /// Settings, and it stays changed after the app exits. Turning it on sets it
  /// to "My devices only". See [isNearbyShareEnabled] for why it matters.
  ///
  /// Returns `true` once the setting is written. Does nothing and returns
  /// `false` on non-Windows platforms.
  Future<bool> setNearbyShareEnabled({required bool enabled}) async {
    if (!Platform.isWindows) return false;
    return await _methodChannel.invokeMethod<bool>(
          'setNearbyShareEnabled',
          enabled,
        ) ??
        false;
  }

  /// Checks if Windows "Share across devices" is enabled.
  ///
  /// While it is on, Windows broadcasts a beacon of its own. On an adapter
  /// with a single advertising set it takes turns with this plugin's
  /// advertisement, which is then on air for only about one second in every
  /// six. Nearby Sharing starts the same beacon, so check
  /// [isNearbyShareEnabled] as well. Returns `false` on non-Windows platforms.
  Future<bool> isShareAcrossDevicesEnabled() async {
    if (!Platform.isWindows) return false;
    return await _methodChannel.invokeMethod<bool>(
          'isShareAcrossDevicesEnabled',
        ) ??
        false;
  }

  /// Returns `true` if the Windows Bluetooth adapter supports the Bluetooth 5
  /// extended advertising format.
  ///
  /// An adapter without it advertises from a single set, which is the case in
  /// which the beacons described under [isShareAcrossDevicesEnabled] take
  /// turns with this plugin's advertisement. Windows only; returns `false`
  /// elsewhere.
  Future<bool> get isExtendedAdvertisingSupported async {
    if (!Platform.isWindows) return false;
    return await _methodChannel.invokeMethod<bool>(
          'isExtendedAdvertisingSupported',
        ) ??
        false;
  }

  /// Turns Windows "Share across devices" on or off.
  ///
  /// This changes a per-user Windows setting, the same one as the switch in
  /// Settings, and it stays changed after the app exits. Turning it on sets it
  /// to "My devices only", the Windows default. See
  /// [isShareAcrossDevicesEnabled] for why it matters.
  ///
  /// Returns `true` once the setting is written. Does nothing and returns
  /// `false` on non-Windows platforms.
  Future<bool> setShareAcrossDevicesEnabled({required bool enabled}) async {
    if (!Platform.isWindows) return false;
    return await _methodChannel.invokeMethod<bool>(
          'setShareAcrossDevicesEnabled',
          enabled,
        ) ??
        false;
  }

  /// Opens the Windows Location privacy settings page.
  ///
  /// Useful when the user has denied location permission and needs to manually
  /// enable it for the app. Only works on Windows.
  Future<void> openLocationSettings() async {
    if (!Platform.isWindows) return;
    await _methodChannel.invokeMethod('openLocationSettings');
  }

  /// Returns Stream of MTU updates.
  ///
  /// This is the ATT MTU, which is three bytes larger than the largest payload
  /// a notification can carry.
  Stream<int> get onMtuChanged {
    _mtuState ??= _mtuEvents.stream().cast<int>().distinct().map(
          (dynamic event) => event as int,
        );
    return _mtuState!;
  }

  /// Returns Stream of state.
  ///
  /// After listening to this Stream, you'll be notified about changes in
  /// peripheral state.
  Stream<PeripheralState>? get onPeripheralStateChanged {
    _peripheralState ??= _stateEvents.stream().map(
          (dynamic event) => PeripheralState.values[event as int],
        );
    return _peripheralState!;
  }

  /// Returns a Stream of what centrals write, with the characteristic each
  /// write landed on.
  ///
  /// Use this over [onDataReceived] where the service serves more than one
  /// characteristic a central can write to.
  Stream<GattWrite> get onGattWrite {
    _gattWrites ??= _dataEvents.stream().map(
          (dynamic event) => GattWrite(
            characteristicUuid:
                (event as Map)['characteristicUuid'] as String? ?? '',
            data: event['data'] as Uint8List,
          ),
        );
    return _gattWrites!;
  }

  /// Returns Stream of data received from connected centrals.
  ///
  /// After listening to this Stream, you'll be notified when data is written to
  /// a characteristic a central may write to. It reports the bytes alone; see
  /// [onGattWrite] for which characteristic they arrived on.
  Stream<Uint8List> get onDataReceived {
    _dataReceived ??= _dataEvents.stream().map(
          (dynamic event) => (event as Map)['data'] as Uint8List,
        );
    return _dataReceived!;
  }

  /// Returns a Stream of whether a central is subscribed to any notifying
  /// characteristic.
  ///
  /// Emits `true` once the first central subscribes and `false` when the last
  /// one goes away, which brackets the window in which [sendData] can deliver.
  /// See [onCharacteristicSubscriptionChanged] for which characteristic a
  /// central subscribed to.
  Stream<bool> get onSubscriptionChanged {
    // The newest event carries the current anySubscribed, so that one alone
    // is replayed.
    _subscriptionChanged ??= _subscriptionEvents
        .stream(newestOnly: true)
        .map((dynamic event) => (event as Map)['anySubscribed'] as bool)
        .distinct();
    return _subscriptionChanged!;
  }

  /// Returns a Stream of per-characteristic subscription changes.
  ///
  /// Emits whenever a characteristic gains its first subscribed central or
  /// loses its last one, which is what decides whether [sendData] can deliver
  /// on that one.
  Stream<GattSubscription> get onCharacteristicSubscriptionChanged {
    _characteristicSubscriptions ??= _subscriptionEvents.stream().map(
          (dynamic event) => GattSubscription(
            characteristicUuid:
                (event as Map)['characteristicUuid'] as String? ?? '',
            subscribed: event['subscribed'] as bool? ?? false,
          ),
        );
    return _characteristicSubscriptions!;
  }
}

/// One native listen on [_channel], shared by every Dart listener.
///
/// The native side only sends the current state when it is first listened
/// to, so a listener that joins later is given the newest event per key
/// first, unless [_remember] is off.
class _SharedEventStream {
  _SharedEventStream(
    this._channel, {
    bool remember = true,
    Object? Function(dynamic event)? keyOf,
  })  : _remember = remember,
        _keyOf = keyOf;

  final EventChannel _channel;
  final bool _remember;
  final Object? Function(dynamic event)? _keyOf;

  final _listeners = <MultiStreamController<dynamic>>{};
  // Ordered oldest first, so the last entry is the newest event.
  final _latest = <Object?, dynamic>{};
  StreamSubscription<dynamic>? _subscription;

  Stream<dynamic> stream({bool newestOnly = false}) => Stream.multi(
        (listener) => _onListen(listener, newestOnly: newestOnly),
        isBroadcast: true,
      );

  void _onListen(
    MultiStreamController<dynamic> listener, {
    required bool newestOnly,
  }) {
    final replay = newestOnly && _latest.isNotEmpty
        ? [_latest.values.last]
        : _latest.values;
    listener.onCancel = () async {
      _listeners.remove(listener);
      if (_listeners.isNotEmpty) return;
      // Events are missed while nobody listens, so what was remembered may
      // be stale by the next listen.
      _latest.clear();
      final cancelled = _subscription?.cancel();
      _subscription = null;
      await cancelled;
    };
    replay.forEach(listener.add);
    _listeners.add(listener);
    _subscription ??= _channel.receiveBroadcastStream().listen(
      _onEvent,
      onError: (Object error, StackTrace stackTrace) {
        for (final l in _listeners) {
          l.addError(error, stackTrace);
        }
      },
      onDone: () {
        for (final l in _listeners.toList()) {
          unawaited(l.close());
        }
      },
    );
  }

  void _onEvent(dynamic event) {
    if (_remember) {
      final key = _keyOf?.call(event);
      _latest
        ..remove(key)
        ..[key] = event;
    }
    for (final l in _listeners) {
      l.add(event);
    }
  }
}
