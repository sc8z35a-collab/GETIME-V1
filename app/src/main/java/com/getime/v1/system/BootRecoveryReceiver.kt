package com.getime.v1.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.getime.v1.GetimeApp
import java.util.concurrent.Executors

/**
 * Dedicated exported receiver strictly for BOOT_COMPLETED and MY_PACKAGE_REPLACED (OS-31, OS-32, OS-33, OS-35).
 * Delegates idempotently to GetimeApp without double-calling restoreFromCheckpoint() or double-firing IPC.
 */
class BootRecoveryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val app = GetimeApp.get(context)
        val pending = goAsync()
        bootExecutor.execute {
            try {
                app.reconcileAfterBootOrUpgrade()
                app.engine.flushCheckpoint(timeoutMs = 1_500L)
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val bootExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "getime-boot-recovery").apply { isDaemon = false }
        }
    }
}
