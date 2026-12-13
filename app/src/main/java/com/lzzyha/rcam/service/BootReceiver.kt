package com.lzzyha.rcam.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lzzyha.rcam.R
import com.lzzyha.rcam.node.Prefs

/**
 * Restores the camera node after a reboot.
 *
 * Android 14+ refuses to start a camera/microphone foreground service from BOOT_COMPLETED,
 * so on those versions the receiver only posts a tap-to-start notification.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        val prefs = Prefs(context)
        if (!prefs.bootStart()) return

        val started = runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, CameraServerService::class.java)
                    .setAction(CameraServerService.ACTION_REFRESH_PIN),
            )
        }.isSuccess
        Log.i("RCam-Boot", "auto start after boot: started=$started")
        if (!started) notifyTapToStart(context)
    }

    private fun notifyTapToStart(context: Context) {
        runCatching {
            Notifications.ensureChannel(context)
            val notification = Notifications.build(
                context,
                context.getString(R.string.app_name),
                "重启后需要点一下才能恢复相机服务",
                allowStop = false,
            )
            NotificationManagerCompat.from(context).notify(2001, notification)
        }
    }
}