package com.larkplayer.app

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.WorkManager
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.larkplayer.core.update.UpdateManager
import com.larkplayer.feature.equalizer.EqualizerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dagger.hilt.android.HiltAndroidApp
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltAndroidApp
class LarkApp : Application() {
    @Inject lateinit var workerFactory: HiltWorkerFactory

    /**
     * Instantiated at startup on purpose: the equalizer lives in the audio
     * sink, so restoring the saved curve here makes it global for every song
     * without the user opening the equalizer screen first.
     */
    @Inject lateinit var equalizerManager: EqualizerManager

    /**
     * Album art is cached on disk and in memory. The singleton is created lazily
     * on the first image request (after the first frame), so nothing image
     * related runs during app startup.
     */
    private fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("lark_image_cache"))
                .maxSizeBytes(64L * 1024 * 1024)
                .build()
        }
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.25).build() }
        .build()

    /**
     * Installed before [onCreate] (and therefore before Hilt builds the graph)
     * so even a startup crash while injecting dependencies is recorded.
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        installCrashLogger()
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())
        // Only stores a factory; the ImageLoader itself is built on first use.
        // (Implementing ImageLoaderFactory breaks Hilt's generated Application.)
        Coil.setImageLoader { newImageLoader() }

        // Nothing here touches disk, network or the worker database. The first
        // Compose frame is the only thing that runs on the main thread.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Apply the saved equalizer curve before the first track starts.
            runCatching { equalizerManager.restore() }
            // WorkManager's manifest initializer was removed: start it after the
            // UI is already visible so its DB/openHelper work is not on the
            // cold-start path.
            delay(1_500)
            withContext(Dispatchers.Main) {
                runCatching {
                    if (runCatching { WorkManager.getInstance(this@LarkApp) }.isFailure) {
                        WorkManager.initialize(
                            this@LarkApp,
                            Configuration.Builder().setWorkerFactory(workerFactory).build(),
                        )
                    }
                }
            }
            UpdateManager.initFromPackage(this@LarkApp)
            delay(20_000)
            UpdateManager.checkNow(manual = false)
        }
    }

    /** Chain a handler that persists the crash before the process dies. */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { writeCrashReport(thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /**
     * Writes the crash in two places: app-specific external storage (pullable
     * over USB) and the public Downloads folder through MediaStore, which is
     * the only one a file manager can open on Android 11+.
     */
    private fun writeCrashReport(thread: Thread, throwable: Throwable) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val text = buildString {
            appendLine("LarkClean crash — $stamp")
            appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Thread: ${thread.name}")
            appendLine(Log.getStackTraceString(throwable))
            appendLine()
        }
        runCatching {
            val dir = File(getExternalFilesDir(null), "logs").apply { mkdirs() }
            File(dir, "crash.txt").writeText(text)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, "LarkClean-crash.txt")
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching
                resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
        }
    }
}
