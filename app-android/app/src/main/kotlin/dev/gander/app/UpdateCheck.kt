package dev.gander.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** 后台每 6 小时查一次 gander-b* release；App 或模块有新版就发一条通知（同一个 release 只通知一次）。 */
object UpdateCheck {
    private const val WORK = "gander-update-check"
    private const val CHANNEL = "update"
    private const val NOTIFY_ID = 2024

    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<UpdateCheckWorker>(6, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun run(ctx: Context) {
        val r = Updater.latest() ?: return
        val app = r.apkUrl != null && r.appCode > BuildConfig.VERSION_CODE
        val mod = r.moduleUrl != null && try {
            val m = ModuleManager.state()
            m.installed && r.moduleCode > maxOf(m.activeCode, m.pendingCode)
        } catch (_: Exception) { false }
        if (!app && !mod) return
        val sp = ctx.getSharedPreferences("update", Context.MODE_PRIVATE)
        if (sp.getString("notified", null) == r.tag) return
        if (notify(ctx, r, app, mod)) sp.edit().putString("notified", r.tag).apply()
    }

    private fun notify(ctx: Context, r: Updater.Release, app: Boolean, mod: Boolean): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "更新", NotificationManager.IMPORTANCE_DEFAULT))
        val what = when { app && mod -> "App 和模块"; app -> "App"; else -> "模块" }
        val pi = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("open", "settings"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Gander 有新版本")
            .setContentText("$what 可更新（${r.tag}${if (mod) " · " + r.moduleVersion else ""}），到设置里更新")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFY_ID, n)
        return true
    }
}

class UpdateCheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        try { UpdateCheck.run(applicationContext) } catch (_: Exception) { }
        return Result.success()
    }
}
