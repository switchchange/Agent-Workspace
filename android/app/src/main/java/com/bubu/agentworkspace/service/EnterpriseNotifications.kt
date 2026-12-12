package com.bubu.agentworkspace.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.bubu.agentworkspace.data.local.AppDatabase
import com.bubu.agentworkspace.data.local.entity.ScheduledNotificationEntity
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Enterprise v1.5 — Scheduled Persistent Notifications.
 * WorkManager one-time / daily-periodic; BootReceiver re-arms every
 * enabled schedule after reboot (WorkManager itself also persists,
 * this is belt-and-braces for exact re-scheduling).
 */
@HiltWorker
class ScheduledNotificationWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val title = inputData.getString(KEY_TITLE) ?: "Agent Workspace"
        val body = inputData.getString(KEY_BODY) ?: ""
        val id = inputData.getString(KEY_ID) ?: "scheduled"
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Agent Workspace", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(id.hashCode(), notification) }
        return Result.success()
    }

    companion object {
        const val CHANNEL = "agent_workspace_scheduled"
        const val KEY_ID = "id"
        const val KEY_TITLE = "title"
        const val KEY_BODY = "body"
    }
}

object NotificationScheduler {
    fun schedule(context: Context, item: ScheduledNotificationEntity) {
        val data = Data.Builder()
            .putString(ScheduledNotificationWorker.KEY_ID, item.id)
            .putString(ScheduledNotificationWorker.KEY_TITLE, item.title)
            .putString(ScheduledNotificationWorker.KEY_BODY, item.body)
            .build()
        val delay = (item.triggerAtMillis - System.currentTimeMillis()).coerceAtLeast(0L)
        val wm = WorkManager.getInstance(context)
        if (item.repeatDaily) {
            val request = PeriodicWorkRequestBuilder<ScheduledNotificationWorker>(1, TimeUnit.DAYS)
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(data)
                .build()
            wm.enqueueUniquePeriodicWork("notif_${item.id}", ExistingPeriodicWorkPolicy.UPDATE, request)
        } else {
            val request = OneTimeWorkRequestBuilder<ScheduledNotificationWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(data)
                .build()
            wm.enqueueUniqueWork("notif_${item.id}", ExistingWorkPolicy.REPLACE, request)
        }
    }

    fun cancel(context: Context, id: String) {
        WorkManager.getInstance(context).cancelUniqueWork("notif_$id")
    }
}

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface BootReceiverEntryPoint {
    fun scheduledNotificationDao(): com.bubu.agentworkspace.data.local.dao.ScheduledNotificationDao
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val entryPoint = dagger.hilt.android.EntryPointAccessors.fromApplication(
                    context.applicationContext,
                    BootReceiverEntryPoint::class.java,
                )
                entryPoint.scheduledNotificationDao().enabledOnce()
                    .filter { it.repeatDaily || it.triggerAtMillis > System.currentTimeMillis() }
                    .forEach { NotificationScheduler.schedule(context, it) }
            } catch (_: Exception) {
                // Never crash the boot path.
            } finally {
                pending.finish()
            }
        }
    }
}
