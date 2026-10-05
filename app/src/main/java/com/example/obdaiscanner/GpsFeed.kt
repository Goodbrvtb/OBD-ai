package com.example.obdaiscanner

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * GPS телефона как доп. канал к OBD (идея AndrOBD GpsProvider).
 * LocationManager без Play Services — работает на чистом AOSP.
 */
object GpsFeed {

    data class Fix(
        val tMs: Long,
        val lat: Double,
        val lon: Double,
        val altM: Double?,
        val speedKmh: Double?,
        val accuracyM: Float?
    )

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var last: Fix? = null

    @Volatile
    private var running = false

    private val lock = Any()
    private var locationManager: LocationManager? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            last = location.toFix()
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    fun lastFix(): Fix? = last

    fun isRunning(): Boolean = running

    fun hasPermission(context: Context? = appCtx): Boolean {
        val ctx = context ?: return false
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * Запуск обновлений. Без разрешения — no-op (false).
     * @return true если подписка оформлена.
     */
    @SuppressLint("MissingPermission")
    fun start(context: Context, minTimeMs: Long = 1_000L, minDistanceM: Float = 0f): Boolean {
        val ctx = context.applicationContext
        appCtx = ctx
        if (!hasPermission(ctx)) {
            DebugLog.w("GpsFeed: нет разрешения LOCATION")
            return false
        }
        synchronized(lock) {
            if (running) return true
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            locationManager = lm
            var subscribed = false
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            providers.forEach { provider ->
                try {
                    if (!lm.isProviderEnabled(provider)) return@forEach
                    lm.requestLocationUpdates(provider, minTimeMs, minDistanceM, listener, Looper.getMainLooper())
                    subscribed = true
                    lm.getLastKnownLocation(provider)?.let { loc ->
                        if (last == null || (loc.time > (last?.tMs ?: 0L))) {
                            last = loc.toFix()
                        }
                    }
                } catch (e: SecurityException) {
                    DebugLog.w("GpsFeed $provider: ${e.message}")
                } catch (e: Exception) {
                    DebugLog.w("GpsFeed $provider: ${e.message}")
                }
            }
            running = subscribed
            if (subscribed) DebugLog.i("GpsFeed: старт")
            return subscribed
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!running) return
            try {
                locationManager?.removeUpdates(listener)
            } catch (_: Exception) {
            }
            locationManager = null
            running = false
            DebugLog.i("GpsFeed: стоп")
        }
    }

    /** Очистить кэш точки (не останавливает подписку). */
    fun clearLast() {
        last = null
    }

    private fun Location.toFix(): Fix = Fix(
        tMs = if (time > 0L) time else System.currentTimeMillis(),
        lat = latitude,
        lon = longitude,
        altM = if (hasAltitude()) altitude else null,
        speedKmh = if (hasSpeed()) (speed * 3.6).toDouble() else null,
        accuracyM = if (hasAccuracy()) accuracy else null
    )
}
