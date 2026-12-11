import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_ble_peripheral/flutter_ble_peripheral.dart';
import 'package:flutter_test/flutter_test.dart';

/// Stands in for the native side of an event channel, which keeps one sink
/// for whoever listened last.
class FakeEventChannel {
  FakeEventChannel(String name) : channel = EventChannel(name);

  final EventChannel channel;
  MockStreamHandlerEventSink? sink;
  int listens = 0;
  int cancels = 0;

  /// Sent to every new native listener, like the state handlers do.
  Object? replayOnListen;

  void install() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockStreamHandler(
      channel,
      MockStreamHandler.inline(
        onListen: (arguments, events) {
          listens++;
          sink = events;
          if (replayOnListen != null) events.success(replayOnListen);
        },
        onCancel: (arguments) {
          cancels++;
          sink = null;
        },
      ),
    );
  }

  void uninstall() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockStreamHandler(channel, null);
  }

  void emit(Object? event) => sink!.success(event);
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const prefix = 'dev.steenbakker.flutter_ble_peripheral';
  final blePeripheral = FlutterBlePeripheral();
  late FakeEventChannel state;
  late FakeEventChannel data;
  late FakeEventChannel subscription;
  late FakeEventChannel mtu;
  final subscriptions = <StreamSubscription<dynamic>>[];

  setUp(() {
    state = FakeEventChannel('$prefix/ble_state_changed')..install();
    data = FakeEventChannel('$prefix/ble_data_received')..install();
    subscription = FakeEventChannel('$prefix/ble_subscription_changed')
      ..install();
    mtu = FakeEventChannel('$prefix/ble_mtu_changed')..install();
  });

  tearDown(() async {
    for (final s in subscriptions) {
      await s.cancel();
    }
    subscriptions.clear();
    state.uninstall();
    data.uninstall();
    subscription.uninstall();
    mtu.uninstall();
  });

  List<T> collect<T>(Stream<T> stream) {
    final events = <T>[];
    subscriptions.add(stream.listen(events.add));
    return events;
  }

  Map<String, Object> subscriptionEvent(
    String uuid, {
    required bool subscribed,
    required bool anySubscribed,
  }) =>
      {
        'characteristicUuid': uuid,
        'subscribed': subscribed,
        'anySubscribed': anySubscribed,
      };

  test('both subscription getters receive the same events', () async {
    final any = collect(blePeripheral.onSubscriptionChanged);
    final perCharacteristic =
        collect(blePeripheral.onCharacteristicSubscriptionChanged);
    await pumpEventQueue();

    subscription
        .emit(subscriptionEvent('a', subscribed: true, anySubscribed: true));
    await pumpEventQueue();

    expect(subscription.listens, 1);
    expect(any, [true]);
    expect(perCharacteristic.single.characteristicUuid, 'a');
    expect(perCharacteristic.single.subscribed, isTrue);
  });

  test('cancelling one data getter keeps the other alive', () async {
    final writes = collect(blePeripheral.onGattWrite);
    final bytes = <Uint8List>[];
    final bytesSubscription = blePeripheral.onDataReceived.listen(bytes.add);
    await pumpEventQueue();

    data.emit({
      'characteristicUuid': 'rx',
      'data': Uint8List.fromList([1]),
    });
    await pumpEventQueue();
    await bytesSubscription.cancel();
    data.emit({
      'characteristicUuid': 'rx',
      'data': Uint8List.fromList([2]),
    });
    await pumpEventQueue();

    expect(data.cancels, 0);
    expect(bytes, [
      [1],
    ]);
    expect(writes.map((w) => w.data), [
      [1],
      [2],
    ]);
  });

  test('a late state listener gets the current state', () async {
    state.replayOnListen = PeripheralState.idle.index;
    final first = collect(blePeripheral.onPeripheralStateChanged!);
    await pumpEventQueue();
    state.emit(PeripheralState.advertising.index);
    await pumpEventQueue();

    final late = collect(blePeripheral.onPeripheralStateChanged!);
    await pumpEventQueue();

    expect(state.listens, 1);
    expect(first, [PeripheralState.idle, PeripheralState.advertising]);
    expect(late, [PeripheralState.advertising]);
  });

  test('a late subscription listener gets the state of every characteristic',
      () async {
    collect(blePeripheral.onSubscriptionChanged);
    await pumpEventQueue();
    subscription
      ..emit(subscriptionEvent('a', subscribed: true, anySubscribed: true))
      ..emit(subscriptionEvent('b', subscribed: true, anySubscribed: true))
      ..emit(subscriptionEvent('b', subscribed: false, anySubscribed: true))
      ..emit(subscriptionEvent('a', subscribed: false, anySubscribed: false));
    await pumpEventQueue();

    final any = collect(blePeripheral.onSubscriptionChanged);
    final perCharacteristic =
        collect(blePeripheral.onCharacteristicSubscriptionChanged);
    await pumpEventQueue();

    expect(any, [false]);
    expect(
      perCharacteristic.map((e) => (e.characteristicUuid, e.subscribed)),
      [('b', false), ('a', false)],
    );
  });

  test('a late MTU listener waits for the next MTU', () async {
    final first = collect(blePeripheral.onMtuChanged);
    await pumpEventQueue();
    mtu.emit(185);
    await pumpEventQueue();

    final late = collect(blePeripheral.onMtuChanged);
    await pumpEventQueue();
    mtu.emit(247);
    await pumpEventQueue();

    expect(mtu.listens, 1);
    expect(first, [185, 247]);
    expect(late, [247]);
  });

  test('forgets the state once nobody listens', () async {
    final first = blePeripheral.onPeripheralStateChanged!.listen((_) {});
    await pumpEventQueue();
    state.emit(PeripheralState.advertising.index);
    await pumpEventQueue();
    await first.cancel();
    await pumpEventQueue();

    state.replayOnListen = PeripheralState.idle.index;
    final next = collect(blePeripheral.onPeripheralStateChanged!);
    await pumpEventQueue();

    expect(state.cancels, 1);
    expect(next, [PeripheralState.idle]);
  });
}
