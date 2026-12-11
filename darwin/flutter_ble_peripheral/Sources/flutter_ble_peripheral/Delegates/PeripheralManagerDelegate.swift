//
//  PeripheralManagerDelegate.swift
//  flutter_ble_peripheral
//
//  Created by Julian Steenbakker on 25/03/2022.
//

import Foundation
import CoreBluetooth
#if os(iOS)
import Flutter
#else
import FlutterMacOS
#endif

extension FlutterBlePeripheralManager: CBPeripheralManagerDelegate {

    /**
     Core Bluetooth relaunched the app into the background and is handing back the
     advertisement and services it kept running in the meantime.

     This arrives before `peripheralManagerDidUpdateState`, and long before Dart has
     attached to the event channels, which the handlers cover by replaying their last
     value to a new listener.
     */
    func peripheralManager(_ peripheral: CBPeripheralManager, willRestoreState dict: [String: Any]) {
        print("[flutter_ble_peripheral] willRestoreState:", dict)
        restoreState(dict)
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        if peripheral.state != .poweredOn {
            abandonStartsWithoutRadio()
        }
        // Unknown is left alone: it is also the state before the first update,
        // which comes after a background restore has handed the service back.
        if peripheral.state != .poweredOn && peripheral.state != .unknown {
            resetAfterPowerLoss()
        }

        var state: PeripheralState
        switch peripheral.state {
        case .poweredOn:
            // A relaunch into the background comes back with the advertisement
            // already on air, and possibly with a central still subscribed, so idle
            // would be wrong here.
            if anySubscribed {
                state = .connected
            } else if peripheral.isAdvertising {
                state = .advertising
            } else {
                state = .idle
            }
        case .poweredOff:
            state = .poweredOff
        case .resetting:
            state = .idle
        case .unsupported:
            state = .unsupported
        case .unauthorized:
            state = .unauthorized
        case .unknown:
            state = .unknown
        @unknown default:
            state = .unknown
        }
        stateChangedHandler.publishPeripheralState(state: state)

        // After publishing idle, so the advertising state that this produces is
        // not overwritten by the state above.
        if peripheral.state == .poweredOn {
            startPendingAdvertisement()
        }
    }
    
    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: (any Error)?) {
        print("[flutter_ble_peripheral] didStartAdvertising:", error ?? "success")

        guard finishStartInFlight(started: error == nil) else { return }

        if let error = error {
            // Nothing went on air, so the state goes back to where it was before
            // the start, as it does on Android.
            if !anySubscribed {
                stateChangedHandler.publishPeripheralState(state: .idle)
            }
            answerWaitingStart(FlutterError(
                code: String((error as NSError).code),
                message: error.localizedDescription,
                details: "startAdvertising"
            ))
            return
        }

        stateChangedHandler.publishPeripheralState(state: .advertising)

        // Immediately set to connected if a central is already subscribed
        if anySubscribed {
            stateChangedHandler.publishPeripheralState(state: .connected)
        }

        answerWaitingStart(PeripheralBluetoothState.Ready.rawValue)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        print("[flutter_ble_peripheral] didReceiveRead:", request)

        // Core Bluetooth only reports a central once it interacts, so a read is
        // also how a connection first becomes visible here.
        connectedCentrals.insert(request.central.identifier)

        guard let value = readValue(for: request.characteristic.uuid) else {
            peripheralManager.respond(to: request, withResult: .readNotPermitted)
            return
        }

        // A value longer than the MTU is fetched in pieces, each with a larger
        // offset, so only the tail is answered each time.
        guard request.offset <= value.count else {
            peripheralManager.respond(to: request, withResult: .invalidOffset)
            return
        }
        request.value = value.subdata(in: request.offset..<value.count)
        peripheralManager.respond(to: request, withResult: .success)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        print("[flutter_ble_peripheral] didReceiveWrite:", requests)

        // Core Bluetooth takes one answer per callback, given with the first
        // request, and the batch succeeds or fails as a whole. So every request
        // is checked before anything reaches Dart.
        guard let first = requests.first else { return }

        // A long write arrives as several requests on one characteristic, each
        // with its offset, and is published as the one value they make up.
        var values: [CBUUID: Data] = [:]
        var order: [CBUUID] = []

        for request in requests {
            print("[flutter_ble_peripheral] write request:", request)

            connectedCentrals.insert(request.central.identifier)

            let uuid = request.characteristic.uuid

            // Only a characteristic Dart asked to be writable takes a write.
            guard writableUuids.contains(uuid) else {
                print("[flutter_ble_peripheral] Write not supported on characteristic: \(uuid)")
                peripheralManager.respond(to: first, withResult: .writeNotPermitted)
                return
            }

            guard let data = request.value else {
                print("[flutter_ble_peripheral] request.value is nil")
                peripheralManager.respond(to: first, withResult: .invalidAttributeValueLength)
                return
            }

            var value = values[uuid] ?? Data()
            guard request.offset <= value.count else {
                peripheralManager.respond(to: first, withResult: .invalidOffset)
                return
            }
            if values[uuid] == nil { order.append(uuid) }
            value.replaceSubrange(
                request.offset..<min(value.count, request.offset + data.count),
                with: data
            )
            values[uuid] = value
        }

        for uuid in order {
            guard let value = values[uuid], !value.isEmpty else { continue }
            print("[flutter_ble_peripheral] Received \(value.count) bytes on \(uuid)")
            dataReceivedHandler?.publishData(characteristicUuid: uuid, data: value)
        }

        peripheralManager.respond(to: first, withResult: .success)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        print("[flutter_ble_peripheral] didSubscribeTo:", central.identifier, characteristic.uuid)

        guard notifyingUuids.contains(characteristic.uuid) else { return }

        // Update MTU
        self.maximumNotificationSize = central.maximumUpdateValueLength
        print("[flutter_ble_peripheral] MTU updated: \(maximumNotificationSize + 3)")

        // Add to subscriptions and connected centrals
        subscriptions[characteristic.uuid, default: []].insert(central.identifier)
        connectedCentrals.insert(central.identifier)
        publishSubscription(characteristic.uuid)

        let count = subscriptions[characteristic.uuid]?.count ?? 0
        print("[flutter_ble_peripheral] \(characteristic.uuid) subscriber count: \(count)")
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        print("[flutter_ble_peripheral] didUnsubscribeFrom:", central.identifier, characteristic.uuid)

        guard notifyingUuids.contains(characteristic.uuid) else { return }

        subscriptions[characteristic.uuid]?.remove(central.identifier)

        // A central still subscribed to another characteristic is still there.
        if !subscriptions.values.contains(where: { $0.contains(central.identifier) }) {
            connectedCentrals.remove(central.identifier)
        }

        // Payloads still queued were meant for the centrals that left, and would
        // otherwise go to whoever subscribes next.
        if subscriptions[characteristic.uuid]?.isEmpty ?? true {
            notifyQueues[characteristic.uuid] = nil
        }
        publishSubscription(characteristic.uuid)

        let count = subscriptions[characteristic.uuid]?.count ?? 0
        print("[flutter_ble_peripheral] \(characteristic.uuid) subscriber count: \(count)")

        // Nothing subscribed anywhere leaves the peripheral where it was before a
        // central turned up.
        if !anySubscribed && !peripheralManager.isAdvertising {
            stateChangedHandler.publishPeripheralState(state: .idle)
        }
    }

    /**
     Reports a service that Core Bluetooth refused.

     Without this a rejected service simply never appears, and the peripheral
     advertises a service uuid it does not actually serve.
     */
    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        didAdd service: CBService,
        error: (any Error)?
    ) {
        if let error = error {
            print("[flutter_ble_peripheral] Failed to add service \(service.uuid):", error)
            // Forgotten, so the next start adds it again rather than taking it
            // for already served.
            if service === currentService {
                clearServedState()
            }
        } else {
            print("[flutter_ble_peripheral] Serving \(service.uuid)")
        }
    }

    /**
     Core Bluetooth is ready to take more notifications.

     `updateValue` drops a payload once the transmit queue is full, so anything
     that did not fit waits here rather than being lost.
     */
    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        print("[flutter_ble_peripheral] ready to update subscribers")
        drainNotifyQueues()
    }
}
