package dev.steenbakker.flutter_ble_peripheral.callbacks

import android.os.Handler
import android.os.Looper
import dev.steenbakker.flutter_ble_peripheral.models.PeripheralBluetoothState
import io.flutter.plugin.common.MethodChannel

/**
 * The answer to one start call, sent once.
 *
 * Android answers a start through a callback, the timeout answers it when that
 * callback never comes, and whichever is first wins. A result may only be sent
 * from the main thread, and the thread a Bluetooth callback arrives on is not
 * part of the contract, so every answer is posted there.
 */
class StartResult(private val result: MethodChannel.Result) {
    private var answered = false
    private val handler = Handler(Looper.getMainLooper())

    /** Set while a GATT service is still being added, which a ready answer waits for. */
    private var awaitingService = false
    private var readyHeld = false

    /**
     * Hold a ready answer back until [serviceAdded], so a service Android refuses
     * can still fail the start. Call on the main thread before starting.
     */
    fun awaitService() {
        awaitingService = true
    }

    /** Send [state] unless the call was already answered. */
    fun success(state: Int) = handler.post {
        if (awaitingService && state == PeripheralBluetoothState.Ready.ordinal) {
            readyHeld = true
        } else if (!answered) {
            answered = true
            result.success(state)
        }
    }

    /** The GATT service is served; send the ready answer held back for it, if any. */
    fun serviceAdded() = handler.post {
        awaitingService = false
        if (readyHeld && !answered) {
            answered = true
            result.success(PeripheralBluetoothState.Ready.ordinal)
        }
    }

    /**
     * Answer a start a newer one replaced as ready, whatever it was still waiting
     * on, since the newer start answers its own caller.
     */
    fun superseded() = handler.post {
        if (!answered) {
            answered = true
            result.success(PeripheralBluetoothState.Ready.ordinal)
        }
    }

    /** Send an error unless the call was already answered. */
    fun error(code: String, message: String?, details: Any?) = handler.post {
        if (!answered) {
            answered = true
            result.error(code, message, details)
        }
    }

    /**
     * On the main thread, give up waiting on Android after [timeoutMs] and answer
     * with an error; [onTimeout] runs only when that answer is the one sent.
     */
    fun timeoutAfter(timeoutMs: Long, onTimeout: () -> Unit) {
        handler.postDelayed({
            if (!answered) {
                answered = true
                result.error(
                    "ADVERTISE_TIMEOUT",
                    "Android did not report the advertisement started within $timeoutMs ms",
                    null
                )
                onTimeout()
            }
        }, timeoutMs)
    }
}
