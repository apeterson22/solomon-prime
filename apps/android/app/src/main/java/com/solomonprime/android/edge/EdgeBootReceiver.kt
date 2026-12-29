package com.solomonprime.android.edge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.solomonprime.android.BuildConfig
import com.solomonprime.android.NodeForegroundService
import java.util.concurrent.TimeUnit

/**
 * Boot-persistent starter for the Rooted Edge profile daemon & WorkManager periodic telemetry sync.
 * Standard/Remote daily drivers stay strictly user-launched unless explicitly enabled.
 */
class EdgeBootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
    if (!BuildConfig.ROOTED_EDGE_PROFILE) return
    try {
      NodeForegroundService.start(context)
      EdgeTelemetrySyncWorker.schedulePeriodic(context)
    } catch (_: Throwable) {
      // Never crash on boot if Android restricts foreground start; WorkManager still runs
      EdgeTelemetrySyncWorker.schedulePeriodic(context)
    }
  }
}

class EdgeTelemetrySyncWorker(
  appContext: Context,
  params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
  override suspend fun doWork(): Result {
    // Lightweight periodic liveness check; active transport stays inside NodeRuntime
    return Result.success()
  }

  companion object {
    private const val WORK_NAME = "solomonprime_edge_periodic_sync"

    fun schedulePeriodic(context: Context) {
      val constraints =
        Constraints.Builder()
          .setRequiredNetworkType(NetworkType.CONNECTED)
          .build()
      val req =
        PeriodicWorkRequestBuilder<EdgeTelemetrySyncWorker>(15, TimeUnit.MINUTES)
          .setConstraints(constraints)
          .build()
      WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        WORK_NAME,
        ExistingPeriodicWorkPolicy.KEEP,
        req,
      )
    }
  }
}
