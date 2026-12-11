package vn.servio.partner.data.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.location.LocationManagerCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** One position fix of the device, as the check-in API wants it (#68). */
data class Fix(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val capturedAtMillis: Long,
    val isMock: Boolean,
)

/**
 * Device position through the platform LocationManager (no Google Play services, same approach as CS-12).
 * Used by PS-04 (anchor), the Online toggle and heartbeats (PS-07), and arriving at the customer (PS-15).
 */
@Singleton
class DeviceLocation @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    val hasPermission: Boolean
        get() = PERMISSIONS.any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    val isEnabled: Boolean
        get() = context.getSystemService<LocationManager>()?.let(LocationManagerCompat::isLocationEnabled) == true

    /**
     * A last-known fix younger than [maxAgeMillis], else the first fresh fix within [timeoutMillis], else the newest
     * last-known fix up to [STALE_FALLBACK_MILLIS] old (the server checks the age where it matters, e.g. arrival).
     * Null when there is no permission, location is off, or none of these exists.
     */
    @SuppressLint("MissingPermission")
    suspend fun current(maxAgeMillis: Long = 60_000, timeoutMillis: Long = 15_000): Fix? {
        if (!hasPermission) return null
        val manager = context.getSystemService<LocationManager>() ?: return null
        if (!LocationManagerCompat.isLocationEnabled(manager)) return null
        val providers = manager.getProviders(true).filter { it != LocationManager.PASSIVE_PROVIDER }
        if (providers.isEmpty()) return null

        val now = System.currentTimeMillis()
        val lastKnown = providers.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
        lastKnown.filter { now - it.time <= maxAgeMillis }.minByOrNull { it.accuracy }?.let { return it.toFix() }

        // Ask every enabled provider at once and keep the first answer: GPS alone rarely gets a fix indoors
        // within the timeout, while fused/network answer in a second or two.
        val candidates = providers.filter { it != LocationManager.GPS_PROVIDER || hasFinePermission() }.ifEmpty { providers }
        withTimeoutOrNull(timeoutMillis) { firstFix(manager, candidates) }?.let { return it }
        return lastKnown.filter { now - it.time <= STALE_FALLBACK_MILLIS }.maxByOrNull { it.time }?.toFix()
    }

    @SuppressLint("MissingPermission")
    private suspend fun firstFix(manager: LocationManager, candidates: List<String>): Fix? =
        suspendCancellableCoroutine { continuation ->
            val signals = candidates.map { CancellationSignal() }
            val done = AtomicBoolean(false)
            val pending = AtomicInteger(candidates.size)
            fun finish(fix: Fix?) {
                if (done.compareAndSet(false, true)) {
                    signals.forEach { it.cancel() }
                    continuation.resume(fix)
                }
            }
            fun noAnswer() {
                if (pending.decrementAndGet() == 0) finish(null)
            }
            continuation.invokeOnCancellation { signals.forEach { it.cancel() } }
            candidates.forEachIndexed { index, provider ->
                runCatching {
                    LocationManagerCompat.getCurrentLocation(
                        manager, provider, signals[index], ContextCompat.getMainExecutor(context),
                    ) { location -> if (location != null) finish(location.toFix()) else noAnswer() }
                }.onFailure { noAnswer() }
            }
        }

    private fun hasFinePermission() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    companion object {
        /** How old a last-known fix may be when no fresh one arrives in time. */
        const val STALE_FALLBACK_MILLIS = 30 * 60_000L

        val PERMISSIONS = arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)

        fun Location.toFix() = Fix(
            latitude = latitude,
            longitude = longitude,
            accuracy = if (hasAccuracy()) accuracy else 9_999f,
            capturedAtMillis = time,
            isMock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) isMock else @Suppress("DEPRECATION") isFromMockProvider,
        )
    }
}
