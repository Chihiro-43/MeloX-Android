package moe.ouom.neriplayer.common.logging

import android.util.Log

/**
 * Minimal logging shim so NeriPlayer's vendored JNI bridge compiles inside MeloX
 * without pulling in NeriPlayer's full logging stack.
 */
internal object NPLogger {
    fun e(tag: String, message: String, error: Throwable? = null) {
        if (error != null) Log.e(tag, message, error) else Log.e(tag, message)
    }
}