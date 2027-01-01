package com.lzzyha.rcam.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lzzyha.rcam.R
import com.lzzyha.rcam.node.Prefs

/**
 * Restores the camera node after a reboot (and after an app update).
 *
 * Android 14+ refuses to start a camera/microphone foreground service from the background
 * unless the app is exempt. Granting "display over other apps" (SYSTEM_ALERT_WINDOW) is one
 * of the documented exemptions, so the boot path checks for it and, when missing, falls back
 * to a tap-to-start notification instead of failing silently.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON"
        val isUnlock = action == Intent.ACTION_USER_UNLOCKED
        val isUpdate = action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!isBoot && !isUnlock && !isUpdate) return

        if (!Prefs(context).bootStart()) return

        // LOCKED_BOOT_COMPLETED 时用户还没解锁，相机和存储都不可用，等解锁广播再试。
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            Log.i(TAG, "locked boot: waiting for user unlock")
            return
        }

        val pending = goAsync()
        val handler = Handler(Looper.getMainLooper())
        val delays = longArrayOf(0, 2500, 6000)
        var attempt = 0
        var done = false

        fun startService(): Boolean {
            val result = runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, CameraServerService::class.java)
                        .setAction(CameraServerService.ACTION_REFRESH_PIN),
                )
            }
            val ok = result.isSuccess
            Log.i(TAG, "auto start on $action: attempt=$attempt ok=$ok err=${result.exceptionOrNull()?.message}")
            return ok
        }

        fun tryStart() {
            if (done) return
            if (startService()) {
                done = true
                launchCoverUi(context)
                pending.finish()
                return
            }
            attempt += 1
            if (attempt < delays.size) {
                handler.postDelayed({ tryStart() }, delays[attempt])
            } else {
                done = true
                notifyTapToStart(context)
                pending.finish()
            }
        }
        tryStart()
    }

    /**
     * Action-cam boot: bring the viewfinder up on the cover display right away, so a
     * reboot lands on the camera instead of a black cover. SYSTEM_ALERT_WINDOW (already
     * required for the service autostart) doubles as the background-activity exemption.
     */
    private fun launchCoverUi(context: Context) {
        runCatching {
            val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
            // FLAG_PRIVATE marks virtual displays; keep only physical panels.
            val cover = dm?.displays
                ?.filter { it.isValid && (it.flags and android.view.Display.FLAG_PRIVATE) == 0 }
                ?.minByOrNull { it.mode.physicalWidth.toLong() * it.mode.physicalHeight }
            val intent = Intent(context, com.lzzyha.rcam.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (cover != null && android.os.Build.VERSION.SDK_INT >= 26) {
                val options = android.app.ActivityOptions.makeBasic()
                options.launchDisplayId = cover.displayId
                context.startActivity(intent, options.toBundle())
            } else {
                context.startActivity(intent)
            }
            Log.i(TAG, "cover UI launched on display ${cover?.displayId}")
        }.onFailure { Log.w(TAG, "cover UI launch failed: ${it.message}") }
    }

    private fun notifyTapToStart(context: Context) {
        runCatching {
            Notifications.ensureChannel(context)
            val text = if (Settings.canDrawOverlays(context)) {
                "重启后需要点一下才能恢复相机服务"
            } else {
                "重启后需要点一下才能恢复相机服务；在应用里允许「悬浮窗」即可全自动"
            }
            val notification = Notifications.build(
                context,
                context.getString(R.string.app_name),
                text,
                allowStop = false,
            )
            NotificationManagerCompat.from(context).notify(2001, notification)
        }
    }

    private companion object {
        const val TAG = "RCam-Boot"
    }
}
