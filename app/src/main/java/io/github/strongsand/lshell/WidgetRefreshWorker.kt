package io.github.strongsand.lshell

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/** One read per run, only while at least one widget is on the home screen. */
class WidgetRefreshWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (OrbitWidgetUpdates.installed(applicationContext).isEmpty()) {
            WidgetRefreshSchedule.configure(applicationContext)
            return Result.success()
        }
        return try {
            OrbitWidgetUpdates.refresh(applicationContext)
            Result.success()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { Result.success() } // The next period reads again; no retry burst.
    }
}

internal object WidgetRefreshSchedule {
    const val PERIOD_MINUTES = 15L
    private const val PERIODIC = "orbit_widget_periodic"
    private const val NOW = "orbit_widget_now"

    /** No network constraint: Android may not validate a Starlink Wi-Fi without internet. */
    fun configure(context: Context) {
        val work = WorkManager.getInstance(context.applicationContext)
        if (OrbitWidgetUpdates.installed(context).isEmpty()) {
            work.cancelUniqueWork(PERIODIC)
            return
        }
        work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<WidgetRefreshWorker>(PERIOD_MINUTES, TimeUnit.MINUTES).build())
    }

    fun refreshNow(context: Context) {
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<WidgetRefreshWorker>().build())
    }
}

/** Jobs persisted by much older versions under other names. */
internal fun cancelWidgetRefresh(context: Context) {
    WorkManager.getInstance(context.applicationContext).apply {
        cancelUniqueWork("dish_widget_refresh")
        cancelUniqueWork("dish_widget_refresh_now")
    }
}
