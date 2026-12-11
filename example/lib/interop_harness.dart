// The peripheral half of the interop harness.
//
// It is not a demo. It starts advertising and serving the GATT service as soon
// as it launches, echoes back anything a central writes, and reports what it
// sees on stdout as `HARNESS|` lines for `tool/interop_test.dart` in
// flutter_ble_central to read.
//
// The central steers it mid-run through a control characteristic: it opens a
// run, asks for a report of what this side saw (connection, MTU, subscribing
// and unsubscribing, how many writes arrived, and later the disconnect), asks
// for a notification larger than the MTU, which is expected to throw, and asks
// for `start` to be called again with the same service. Each answer is a
// `CHECK` line, which the driver puts in the same table as the central's.
//
// When Bluetooth is turned back on after being off, it starts advertising
// again, which is what the driver's `--manual` steps rely on.
//
// Two things it cannot cover, because a scripted run cannot background or kill
// an app and then talk to it: advertising from a foreground service with no
// activity attached, and the state restoration that hands a relaunched app its
// advertisement back. Both stay manual.
//
// Run it with:
//
//     flutter run -d <device> -t lib/interop_harness.dart
//
// The other half is `example/lib/interop_harness.dart` in flutter_ble_central.

import 'dart:async';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter_ble_peripheral/flutter_ble_peripheral.dart';

/// The service the harness serves. The central half looks for exactly this, and
/// it is the one both example apps use, so a hand-run example also finds it.
const harnessServiceUuid = 'bf27730d-860a-4e09-889c-2d8b6a9e0fe7';

/// What the two halves speak, reported in `READY` by both.
///
/// The halves live in different repositories and are checked out separately,
/// so the driver refuses to pair two that disagree. Kept in step with
/// `harnessProtocolVersion` in flutter_ble_central; bump both on any change to
/// the layout, the commands or the echo.
const harnessProtocolVersion = 2;

/// The name advertised alongside it, so a person watching a scanner can tell
/// the harness apart from the example app.
const harnessLocalName = 'BLE Interop';

/// A third characteristic, served alongside the default TX and RX pair.
///
/// It carries three things the pair cannot prove on its own: that a layout of
/// more than two characteristics is served, that one characteristic can be both
/// written to and notified on, which is the shape BLE-MIDI needs, and that a 16
/// bit uuid reaches the same characteristic as its 128 bit form. It is declared
/// here in the short form and reported back by the plugin in the long one.
const harnessComboUuidShort = 'ff01';

/// [harnessComboUuidShort] as the platform reports it back.
const harnessComboUuid = '0000ff01-0000-1000-8000-00805f9b34fb';

/// A fourth characteristic, readable and nothing else.
///
/// The other three all notify, which on some platforms is what gets a read
/// answered at all, so a characteristic that only reads is the one that proves
/// a plain read is served on its own.
const harnessReadOnlyUuidShort = 'ff02';

/// [harnessReadOnlyUuidShort] as the platform reports it back.
///
/// Nothing seeds it: `sendData` only takes a characteristic that notifies, so
/// what a read of it returns is the platform's own empty default. That a read
/// is answered at all is the point of it.
const harnessReadOnlyUuid = '0000ff02-0000-1000-8000-00805f9b34fb';

/// The control characteristic, written with response and nothing else.
///
/// The central writes one command at a time to it: the first byte names the
/// command and the rest are its arguments, with numbers big endian. Nothing
/// written here is echoed or counted as a write.
const harnessControlUuidShort = 'ff03';

/// [harnessControlUuidShort] as the platform reports it back.
const harnessControlUuid = '0000ff03-0000-1000-8000-00805f9b34fb';

/// `[0x01, version]`: a run starts. Forgets what was seen so far, and checks
/// the central speaks [harnessProtocolVersion].
const commandHello = 0x01;

/// `[0x02, writes (2 bytes)]`: reports what was seen since hello, with the
/// number of writes the central made, then watches for the disconnect.
const commandReport = 0x02;

/// `[0x03, mtu (2 bytes)]`: notifies TX with more than the MTU carries, which
/// `sendData` is expected to refuse.
const commandOversizedNotify = 0x03;

/// `[0x04]`: calls `start` again with the same service, as an app replacing its
/// advertisement would.
const commandRestart = 0x04;

/// The longest write that is echoed as it is. A longer one is answered with a
/// summary, since 20 bytes is all a notification is sure to carry.
const echoLimit = 20;

/// The first byte of that summary: `[0xfe, length (2 bytes), sum (2 bytes)]`,
/// where sum is the bytes added up, modulo 65536.
const summaryMarker = 0xfe;

void main() => runApp(const InteropHarnessApp());

/// Names this platform the way the report does.
String get platformName {
  if (Platform.isAndroid) return 'android';
  if (Platform.isIOS) return 'ios';
  if (Platform.isMacOS) return 'macos';
  if (Platform.isWindows) return 'windows';
  if (Platform.isLinux) return 'linux';
  return 'unknown';
}

/// One line of the protocol the orchestrator reads.
///
/// Anything not prefixed this way is ignored by it, so ordinary framework
/// logging on the same stream does no harm.
void emit(String kind, List<String> fields) {
  // Stdout is the whole point of the harness: the orchestrator reads it.
  // ignore: avoid_print
  print('HARNESS|$kind|${fields.join('|')}');
}

/// The peripheral half of the harness.
class InteropHarnessApp extends StatefulWidget {
  /// Creates the harness app.
  const InteropHarnessApp({super.key});

  @override
  State<InteropHarnessApp> createState() => _InteropHarnessAppState();
}

class _InteropHarnessAppState extends State<InteropHarnessApp> {
  final _peripheral = FlutterBlePeripheral();
  final _log = <String>[];

  final _subscriptions = <StreamSubscription<dynamic>>[];

  /// Echoes go out one after another, so a burst comes back in the order it
  /// arrived even when one send is slow.
  Future<void> _echoes = Future.value();

  // What this side has seen since the central's last hello.
  var _writes = 0;
  var _connectedSeen = false;
  var _txSubscribedSeen = false;
  var _txUnsubscribedSeen = false;
  int? _mtu;
  PeripheralState? _state;
  var _radioWasOff = false;

  /// Set by a report, until the central's disconnect is seen or given up on.
  Timer? _disconnectWatch;

  @override
  void initState() {
    super.initState();
    unawaited(_run());
  }

  @override
  void dispose() {
    for (final subscription in _subscriptions) {
      unawaited(subscription.cancel());
    }
    _disconnectWatch?.cancel();
    unawaited(_peripheral.stop());
    super.dispose();
  }

  void _record(String kind, List<String> fields) {
    emit(kind, fields);
    if (mounted) {
      setState(() => _log.insert(0, '$kind  ${fields.join('  ')}'));
    }
  }

  /// Reports one check made on this side, in the form the central uses.
  void _check(String name, {required bool passed, required String detail}) =>
      _record('CHECK', [name, if (passed) 'PASS' else 'FAIL', detail]);

  /// Brings the peripheral up and leaves it up. Everything after this is driven
  /// by the central.
  Future<void> _run() async {
    try {
      final supported = await _peripheral.isSupported;
      _record('EVENT', ['supported', '$supported']);
      if (!supported) {
        _record('FATAL', ['This device cannot act as a BLE peripheral']);
        return;
      }

      if (!await _awaitPermission()) return;

      // Nobody is in front of the host to answer a dialog, so a Windows beacon
      // that will take turns with the advertisement is only reported.
      if (Platform.isWindows &&
          !await _peripheral.isExtendedAdvertisingSupported) {
        if (await _peripheral.isShareAcrossDevicesEnabled()) {
          _record('EVENT', ['beacon', 'share across devices is on']);
        }
        if (await _peripheral.isNearbyShareEnabled()) {
          _record('EVENT', ['beacon', 'nearby sharing is on']);
        }
      }

      _listen();

      await _start();

      // What the central should find, so a discovery that disagrees is the
      // plugin's fault rather than a stale harness.
      _record('LAYOUT', [
        defaultTxCharacteristicUuid,
        defaultRxCharacteristicUuid,
        harnessComboUuid,
        harnessReadOnlyUuid,
        harnessControlUuid,
      ]);

      _record('READY', [
        platformName,
        harnessServiceUuid,
        '$harnessProtocolVersion',
      ]);

      await _checkLateStateListener();
    } on Object catch (error) {
      _record('FATAL', ['$error']);
    }
  }

  /// Advertises and serves the harness service. Called again, unchanged, by
  /// the restart command and when Bluetooth comes back on.
  Future<PeripheralBluetoothState> _start() => _peripheral.start(
    advertiseData: const AdvertiseDataCore(
      serviceUuid: harnessServiceUuid,
      localName: harnessLocalName,
    ),
    gattServer: const GattServerSettings(
      characteristics: [
        GattCharacteristic.notify(defaultTxCharacteristicUuid),
        GattCharacteristic.write(defaultRxCharacteristicUuid),
        GattCharacteristic(
          uuid: harnessComboUuidShort,
          properties: {
            GattCharacteristicProperty.read,
            GattCharacteristicProperty.write,
            GattCharacteristicProperty.writeWithoutResponse,
            GattCharacteristicProperty.notify,
            GattCharacteristicProperty.indicate,
          },
        ),
        GattCharacteristic(
          uuid: harnessReadOnlyUuidShort,
          properties: {GattCharacteristicProperty.read},
        ),
        GattCharacteristic(
          uuid: harnessControlUuidShort,
          properties: {GattCharacteristicProperty.write},
        ),
      ],
    ),
    androidSettings: const AndroidAdvertiseSettings(
      advertiseSettings: AdvertiseSettings(connectable: true),
    ),
  );

  /// Asks for Bluetooth and waits for whoever is at the device to answer.
  ///
  /// The request answers before the system dialog is dismissed, so the first
  /// run on a device would otherwise fail on a prompt nobody had reached yet.
  Future<bool> _awaitPermission() async {
    var state = await _peripheral.requestPermission();
    _record('EVENT', ['permission', state.name]);

    final deadline = DateTime.now().add(const Duration(seconds: 90));
    while (!_granted(state) && DateTime.now().isBefore(deadline)) {
      _record('WAITING', ['Allow Bluetooth on this device to continue']);
      await Future<void>.delayed(const Duration(seconds: 2));
      state = await _peripheral.hasPermission();
    }

    if (!_granted(state)) {
      _record('FATAL', ['Bluetooth permission is ${state.name}']);
      return false;
    }
    _record('EVENT', ['permission', state.name]);
    return true;
  }

  static bool _granted(PeripheralBluetoothState state) =>
      state == PeripheralBluetoothState.granted ||
      state == PeripheralBluetoothState.ready;

  /// A second listener on the state stream, added once the first has been
  /// listening a while, has to be told the current state rather than wait for
  /// the next change.
  Future<void> _checkLateStateListener() async {
    final stream = _peripheral.onPeripheralStateChanged;
    if (stream == null) return;
    try {
      final state = await stream.first.timeout(const Duration(seconds: 3));
      _check('lateStateListener', passed: true, detail: state.name);
    } on TimeoutException {
      _check(
        'lateStateListener',
        passed: false,
        detail:
            'got nothing in 3s, while the first listener last saw '
            '${_state?.name ?? 'nothing'}',
      );
    }
  }

  /// Follows what the central does to this peripheral, and echoes its writes.
  void _listen() {
    final stateStream = _peripheral.onPeripheralStateChanged;
    if (stateStream != null) {
      _subscriptions.add(
        stateStream.listen((state) {
          _record('EVENT', ['state', state.name]);
          _onState(state);
        }),
      );
    }

    _subscriptions.add(
      _peripheral.onMtuChanged.listen((mtu) {
        _mtu = mtu;
        _record('EVENT', ['mtu', '$mtu']);
      }),
    );

    _subscriptions.add(
      _peripheral.onSubscriptionChanged.listen(
        (subscribed) => _record('EVENT', ['subscribed', '$subscribed']),
      ),
    );

    // Per characteristic, and asked back through isSubscribedTo, so the two
    // ways of answering the same question are checked against each other.
    _subscriptions.add(
      _peripheral.onCharacteristicSubscriptionChanged.listen((event) async {
        _record('EVENT', [
          'subscribed_to',
          event.characteristicUuid,
          '${event.subscribed}',
        ]);
        _onSubscription(event);
        try {
          final live = await _peripheral.isSubscribedTo(
            event.characteristicUuid,
          );
          _record('EVENT', [
            'is_subscribed_to',
            event.characteristicUuid,
            '$live',
          ]);
        } on Object catch (error) {
          _record('EVENT', ['is_subscribed_to_failed', '$error']);
        }
      }),
    );

    // The echo is what lets the central prove a write arrived and a
    // notification comes back, in one round trip. It goes out on the
    // characteristic that was written where that one notifies, so the central
    // can tell per-characteristic routing from a single shared channel; a
    // write-only characteristic has nowhere to answer, and those go back on TX.
    _subscriptions.add(
      _peripheral.onGattWrite.listen((write) {
        final source = write.characteristicUuid.toLowerCase();
        if (source == harnessControlUuid) {
          unawaited(_onCommand(write.data));
          return;
        }
        _writes++;
        _record('EVENT', [
          'received',
          source,
          if (write.data.length > echoLimit)
            '${write.data.length} bytes'
          else
            _hex(write.data),
        ]);

        final target = source == harnessComboUuid
            ? harnessComboUuid
            : defaultTxCharacteristicUuid;
        final reply = write.data.length > echoLimit
            ? _summary(write.data)
            : write.data;
        _echoes = _echoes.then((_) => _echo(reply, target));
      }),
    );
  }

  Future<void> _echo(Uint8List data, String target) async {
    try {
      await _peripheral.sendData(data, characteristicUuid: target);
      _record('EVENT', ['echoed', target, _hex(data)]);
    } on Object catch (error) {
      _record('EVENT', ['echo_failed', target, '$error']);
    }
  }

  static Uint8List _summary(Uint8List data) {
    final sum = data.fold<int>(0, (total, byte) => total + byte) & 0xffff;
    return Uint8List.fromList([
      summaryMarker,
      data.length >> 8,
      data.length & 0xff,
      sum >> 8,
      sum & 0xff,
    ]);
  }

  void _onState(PeripheralState state) {
    final previous = _state;
    _state = state;
    if (state == PeripheralState.connected) _connectedSeen = true;
    if (previous == PeripheralState.connected) {
      _sawDisconnect('the state went from connected to ${state.name}');
    }

    // Bluetooth coming back has dropped the service and the advertisement on
    // every platform, so it is started again, which `--manual` checks for.
    if (state == PeripheralState.poweredOff) {
      _radioWasOff = true;
    } else if (_radioWasOff && state != PeripheralState.unknown) {
      _radioWasOff = false;
      unawaited(_startAfterRadio());
    }
  }

  Future<void> _startAfterRadio() async {
    try {
      final state = await _start().timeout(const Duration(seconds: 20));
      _record('EVENT', ['radio_back', 'started', state.name]);
    } on Object catch (error) {
      _record('EVENT', ['radio_back', 'failed', '$error']);
    }
  }

  void _onSubscription(GattSubscription event) {
    final uuid = event.characteristicUuid.toLowerCase();
    if (uuid == defaultTxCharacteristicUuid.toLowerCase()) {
      if (event.subscribed) {
        _txSubscribedSeen = true;
      } else if (_txSubscribedSeen) {
        _txUnsubscribedSeen = true;
      }
    }
    // The central never unsubscribes from the combined characteristic, so
    // losing that one means the link is gone.
    if (!event.subscribed && uuid == harnessComboUuid) {
      _sawDisconnect('the combo subscription was dropped');
    }
  }

  void _sawDisconnect(String how) {
    final watch = _disconnectWatch;
    if (watch == null) return;
    watch.cancel();
    _disconnectWatch = null;
    _check('disconnected', passed: true, detail: how);
  }

  Future<void> _onCommand(Uint8List command) async {
    if (command.isEmpty) return;
    _record('EVENT', ['command', _hex(command)]);
    int argument() => command.length < 3 ? 0 : command[1] << 8 | command[2];

    switch (command.first) {
      case commandHello:
        await _hello(command.length > 1 ? command[1] : 0);
      case commandReport:
        await _report(argument());
      case commandOversizedNotify:
        await _oversizedNotify(argument());
      case commandRestart:
        await _restart();
      default:
        _record('EVENT', ['unknown_command', _hex(command)]);
    }
  }

  Future<void> _hello(int version) async {
    _disconnectWatch?.cancel();
    _disconnectWatch = null;
    _writes = 0;
    _connectedSeen = _state == PeripheralState.connected;
    _txSubscribedSeen = false;
    _txUnsubscribedSeen = false;

    _check(
      'protocolVersion',
      passed: version == harnessProtocolVersion,
      detail: 'central speaks $version, this side $harnessProtocolVersion',
    );
    if (await _isConnected()) _connectedSeen = true;
  }

  /// Whether a central is attached, by the plugin's own account.
  ///
  /// Asked as well as the state stream, since Core Bluetooth only notices a
  /// central once it writes or subscribes and Windows only once it subscribes.
  Future<bool> _isConnected() async {
    try {
      return await _peripheral.isConnected;
    } on Object {
      return false;
    }
  }

  Future<void> _report(int expectedWrites) async {
    if (await _isConnected()) _connectedSeen = true;

    _check(
      'connected',
      passed: _connectedSeen,
      detail: _connectedSeen
          ? 'seen'
          : 'neither the state stream nor isConnected reported it',
    );
    _check(
      'mtuReported',
      passed: _mtu != null,
      detail: _mtu != null ? '$_mtu' : 'onMtuChanged never fired',
    );
    _check(
      'subscribed',
      passed: _txSubscribedSeen,
      detail: _txSubscribedSeen ? 'TX' : 'no subscription to TX reported',
    );
    _check(
      'unsubscribed',
      passed: _txUnsubscribedSeen,
      detail: _txUnsubscribedSeen
          ? 'TX'
          : 'TX was never reported unsubscribed after subscribing',
    );
    _check(
      'writesReceived',
      passed: _writes == expectedWrites,
      detail: '$_writes received, the central made $expectedWrites',
    );

    // The central disconnects right after asking for this.
    _disconnectWatch = Timer(const Duration(seconds: 20), () {
      _disconnectWatch = null;
      _check(
        'disconnected',
        passed: false,
        detail: 'nothing reported the central leaving within 20s',
      );
    });
  }

  Future<void> _oversizedNotify(int centralMtu) async {
    final mtu = max(centralMtu, _mtu ?? 23);
    final size = mtu - 3 + 8;

    final subscribed = await _peripheral
        .isSubscribedTo(defaultTxCharacteristicUuid)
        .catchError((Object _) => false);
    if (!subscribed) {
      _check(
        'oversizedNotify',
        passed: false,
        detail: 'nobody is subscribed to TX, so an error would prove nothing',
      );
      return;
    }

    try {
      await _peripheral.sendData(
        Uint8List(size),
        characteristicUuid: defaultTxCharacteristicUuid,
      );
      _check(
        'oversizedNotify',
        passed: false,
        detail:
            'expected an error, got success: $size bytes over an MTU of '
            '$mtu',
      );
    } on Object catch (error) {
      _check(
        'oversizedNotify',
        passed: true,
        detail: 'refused $size bytes over an MTU of $mtu: $error',
      );
    }
  }

  Future<void> _restart() async {
    // The write that asked for this is answered first, so the restart does not
    // pull the service out from under its own acknowledgement.
    await Future<void>.delayed(const Duration(milliseconds: 500));
    try {
      final state = await _start().timeout(const Duration(seconds: 20));
      _check(
        'restart',
        passed: state == PeripheralBluetoothState.ready,
        detail: state == PeripheralBluetoothState.ready
            ? 'ready'
            : 'answered ${state.name}, expected ready',
      );
    } on TimeoutException {
      _check('restart', passed: false, detail: 'start never answered in 20s');
    } on Object catch (error) {
      _check('restart', passed: false, detail: '$error');
    }
  }

  static String _hex(Uint8List bytes) =>
      bytes.map((b) => b.toRadixString(16).padLeft(2, '0')).join(' ');

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: ThemeData(colorSchemeSeed: Colors.teal),
      home: Scaffold(
        appBar: AppBar(title: Text('Interop harness — $platformName')),
        body: ListView.builder(
          padding: const EdgeInsets.all(16),
          itemCount: _log.length,
          itemBuilder: (context, index) => Padding(
            padding: const EdgeInsets.symmetric(vertical: 2),
            child: Text(
              _log[index],
              style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
            ),
          ),
        ),
      ),
    );
  }
}
