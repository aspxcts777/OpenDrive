package com.andrerinas.openheadunit.utils

import android.util.Log

object AppLog {
    private const val TAG = "OpenDrive-AA"
    @JvmField @Volatile var LOG_VERBOSE: Boolean = false

    @JvmStatic fun d(msg: String) {
        if (LOG_VERBOSE) Log.d(TAG, msg)
    }

    @JvmStatic fun d(fmt: String, vararg args: Any?) {
        if (LOG_VERBOSE) Log.d(TAG, format(fmt, args))
    }

    @JvmStatic fun i(msg: String) {
        Log.i(TAG, msg)
    }

    @JvmStatic fun i(fmt: String, vararg args: Any?) {
        Log.i(TAG, format(fmt, args))
    }

    @JvmStatic fun w(msg: String) {
        Log.w(TAG, msg)
    }

    @JvmStatic fun w(msg: String, tr: Throwable?) {
        if (tr != null) Log.w(TAG, msg, tr) else Log.w(TAG, msg)
    }

    @JvmStatic fun w(fmt: String, vararg args: Any?) {
        Log.w(TAG, format(fmt, args))
    }

    @JvmStatic fun e(msg: String) {
        Log.e(TAG, msg)
    }

    @JvmStatic fun e(msg: String, tr: Throwable?) {
        if (tr != null) Log.e(TAG, msg, tr) else Log.e(TAG, msg)
    }

    @JvmStatic fun e(tr: Throwable) {
        Log.e(TAG, tr.message ?: tr.javaClass.simpleName, tr)
    }

    @JvmStatic fun e(fmt: String, vararg args: Any?) {
        Log.e(TAG, format(fmt, args))
    }

    private fun format(fmt: String, args: Array<out Any?>): String =
        if (args.isEmpty()) fmt else runCatching { String.format(fmt, *args) }.getOrDefault(fmt)
}
