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

    /** Send [state] unless the call was already answered. */
    fun success(state: Int) = handler.post {
        if (!answered) {
            answered = true
            result.success(state)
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
