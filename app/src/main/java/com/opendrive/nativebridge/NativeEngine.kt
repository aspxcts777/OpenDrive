package com.opendrive.nativebridge

object NativeEngine {
    init {
        System.loadLibrary("opendrive")
    }

    external fun initialize(): Boolean
    external fun getEngineVersion(): String
}
