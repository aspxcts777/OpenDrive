package com.andrerinas.openheadunit.ssl

import com.andrerinas.openheadunit.utils.AppLog
import java.security.Provider
import java.security.Security

object ConscryptInitializer {
    @Volatile private var initialized = false
    @Volatile private var conscryptAvailable = false

    @Synchronized
    fun initialize(): Boolean {
        if (initialized) return conscryptAvailable
        initialized = true
        try {
            val conscrypt = Class.forName("org.conscrypt.Conscrypt")
            val newProviderMethod = conscrypt.getMethod("newProvider")
            val provider = newProviderMethod.invoke(null) as Provider
            val result = Security.insertProviderAt(provider, 1)
            conscryptAvailable = result != -1 || Security.getProvider("Conscrypt") != null
            if (conscryptAvailable) {
                AppLog.i("Conscrypt installed as security provider (position: %d)", result)
            }
        } catch (e: ClassNotFoundException) {
            AppLog.w("Conscrypt library not found, using platform TLS provider", e)
            conscryptAvailable = false
        } catch (e: Exception) {
            AppLog.e("Failed to initialize Conscrypt", e)
            conscryptAvailable = false
        }
        return conscryptAvailable
    }

    fun isAvailable(): Boolean = conscryptAvailable
    fun getProviderName(): String? = if (conscryptAvailable) "Conscrypt" else null
}
