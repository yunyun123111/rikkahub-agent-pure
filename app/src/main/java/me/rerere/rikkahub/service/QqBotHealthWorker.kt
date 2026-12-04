package me.rerere.rikkahub.service

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import me.rerere.rikkahub.data.qq.QqBotPreferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.TimeUnit

private const val TAG = "QqBotHealth"
private const val HEALTH_WORK_NAME = "qq_bot_health"
private const val HEALTH_INTERVAL_MIN = 30L

/**
 * Periodic WorkManager probe that revives [QqBotService] if the OS killed it while enabled.
 */
class QqBotHealthWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val qqPrefs: QqBotPreferences by inject()

    override suspend fun doWork(): Result {
        val cfg = runCatching { qqPrefs.current() }.getOrNull()
        if (cfg == null || !cfg.isUsable) {
            return Result.success()
        }
        if (isServiceRunning()) {
            return Result.success()
        }
        Log.w(TAG, "doWork: QQ bot enabled but service down — restarting")
        runCatching { QqBotService.start(applicationContext) }
            .onFailure { Log.e(TAG, "doWork: failed to restart QQ bot service", it) }
        return Result.success()
    }

    @Suppress("DEPRECATION")
    private fun isServiceRunning(): Boolean {
        val am = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        return am.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == QqBotService::class.java.name
        }
    }

    companion object {
        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<QqBotHealthWorker>(
                HEALTH_INTERVAL_MIN,
                TimeUnit.MINUTES,
            ).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                HEALTH_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(HEALTH_WORK_NAME)
        }
    }
}
