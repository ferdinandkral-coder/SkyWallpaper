package at.ferdinand.skywallpaper

import android.Manifest
import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Gemeinsame Logik: Wetter holen, Bild rendern, als Hintergrund setzen. */
object Updater {
    private const val PERIODIC = "sky_periodic"
    private const val ONCE = "sky_once"

    /** Letzten bekannten Standort holen (ohne auf GPS zu warten). */
    @SuppressLint("MissingPermission")
    fun lastKnownLocation(ctx: Context): Pair<Double, Double>? {
        val fine = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return try {
            lm.getProviders(true)
                .mapNotNull { lm.getLastKnownLocation(it) }
                .maxByOrNull { it.time }
                ?.let { Pair(it.latitude, it.longitude) }
        } catch (e: SecurityException) {
            null
        }
    }

    fun buildScene(
        store: Store, weather: Weather?, time: Long = System.currentTimeMillis(),
        iss: Satellites.SatTrack? = null
    ): SkyRenderer.Scene {
        val sun = Astro.sun(store.lat, store.lon, time)
        return SkyRenderer.Scene(
            elevation = sun.alt,
            sunAz = sun.az,
            weather = weather,
            timeMillis = time,
            lat = store.lat,
            lon = store.lon,
            viewAz = store.viewAz.toDouble(),
            hfov = store.hfov.toDouble(),
            iss = iss
        )
    }

    /**
     * Führt ein komplettes Update aus. Blockierend.
     * @param force true = auch setzen, wenn sich nichts geändert hat
     * @return Statustext
     */
    /** Ist gerade unser animierter Live-Hintergrund aktiv? */
    fun isLiveActive(ctx: Context): Boolean = try {
        WallpaperManager.getInstance(ctx).wallpaperInfo?.packageName == ctx.packageName
    } catch (e: Exception) { false }

    fun runUpdate(ctx: Context, force: Boolean): String {
        val store = Store(ctx)
        // Live-Hintergrund zeichnet selbst (Start- und ggf. Sperrbildschirm) – hier NIE ein Standbild
        // setzen, sonst würde der animierte Sperrbildschirm überschrieben. Nur Standort & Wetter auffrischen.
        if (isLiveActive(ctx)) {
            lastKnownLocation(ctx)?.let { store.saveLocation(it.first, it.second) }
            try { store.cachedWeather = Weather.fetch(store.lat, store.lon) } catch (e: Exception) { }
            return "Live-Hintergrund: Wetter aktualisiert"
        }
        val original = store.loadOriginal() ?: return "Kein Hintergrundbild gespeichert"

        lastKnownLocation(ctx)?.let { store.saveLocation(it.first, it.second) }

        val weather = try {
            Weather.fetch(store.lat, store.lon).also { store.cachedWeather = it }
        } catch (e: Exception) {
            store.cachedWeather
        }

        val now = System.currentTimeMillis()
        val sunAlt = Astro.sun(store.lat, store.lon, now).alt
        // ISS nur abfragen, wenn es bei uns dunkel ist (sonst ist sie nicht zu sehen)
        val iss = if (sunAlt < -4) Satellites.fetchIss(now) else null
        val scene = buildScene(store, weather, now, iss)
        val issUp = iss != null && iss.sunlit &&
            Astro.satellitePos(store.lat, store.lon, iss.lat, iss.lon, iss.altKm).alt > 8

        // Nur neu setzen, wenn sich sichtbar etwas geändert hat
        val key = listOf(
            Math.round(scene.elevation / 1.5),
            Math.round(scene.sunAz / 3),
            weather?.code ?: -1,
            (weather?.cloudCover ?: 0) / 10,
            // nachts drehen sich Sterne & Mond weiter -> jede Viertelstunde neu
            if (scene.elevation < -3) now / 900_000 else now / 3_600_000,
            if (issUp) now else 0
        ).joinToString("_")
        if (!force && key == store.lastKey) {
            original.recycle()
            return "Keine Änderung"
        }

        val result = SkyRenderer.render(original, store.polygon, scene, store.softness, store.structure, store.haze, store.keepColors, null, store.cloudOpacity, store.starsAlways)
        original.recycle()
        applyWallpaper(ctx, result, store.alsoLock)
        result.recycle()
        store.lastKey = key
        // ISS fliegt gerade sichtbar vorbei -> in 1 Minute nochmal aktualisieren
        if (issUp) runOnceInBackground(ctx, 1)
        return "Hintergrund aktualisiert"
    }

    /** Läuft unser Live-Hintergrund auch am Sperrbildschirm? (erst ab Android 14 abfragbar, sonst null) */
    fun isLockLive(ctx: Context): Boolean? {
        if (android.os.Build.VERSION.SDK_INT < 34) return null
        return try {
            WallpaperManager.getInstance(ctx).getWallpaperInfo(WallpaperManager.FLAG_LOCK)
                ?.packageName == ctx.packageName
        } catch (e: Exception) { null }
    }

    fun applyWallpaper(ctx: Context, bmp: android.graphics.Bitmap, alsoLock: Boolean) {
        val wm = WallpaperManager.getInstance(ctx)
        val flags = if (alsoLock) WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
                    else WallpaperManager.FLAG_SYSTEM
        wm.setBitmap(bmp, null, true, flags)
    }

    fun schedule(ctx: Context, enabled: Boolean) {
        val wm = WorkManager.getInstance(ctx)
        if (!enabled) {
            wm.cancelUniqueWork(PERIODIC)
            return
        }
        val req = PeriodicWorkRequestBuilder<SkyWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    fun runOnceInBackground(ctx: Context, delayMinutes: Long = 0) {
        val req = OneTimeWorkRequestBuilder<SkyWorker>()
            .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(ONCE, ExistingWorkPolicy.REPLACE, req)
    }
}

class SkyWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        return try {
            Updater.runUpdate(applicationContext, force = false)
            Result.success()
        } catch (e: Throwable) {
            Result.retry()
        }
    }
}
