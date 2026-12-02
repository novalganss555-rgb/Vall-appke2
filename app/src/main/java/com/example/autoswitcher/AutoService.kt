package com.example.autoswitcher

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

class AutoService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    companion object {
        @Volatile var instance: AutoService? = null
    }

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: Intent?): Boolean {
        stopSequence(); instance = null
        return super.onUnbind(intent)
    }

    fun startSequence(pkgs: List<String>, openSec: Long, homeSec: Long, loop: Boolean) {
        stopSequence()
        if (pkgs.isEmpty()) return
        running = true
        step(pkgs, 0, openSec, homeSec, loop)
    }

    fun stopSequence() {
        running = false
        handler.removeCallbacksAndMessages(null)
    }

    private fun step(pkgs: List<String>, i: Int, openSec: Long, homeSec: Long, loop: Boolean) {
        if (!running) return
        if (i >= pkgs.size) {
            if (loop) step(pkgs, 0, openSec, homeSec, loop)
            else { running = false; performGlobalAction(GLOBAL_ACTION_HOME) }
            return
        }
        // 1) buka aplikasi
        packageManager.getLaunchIntentForPackage(pkgs[i])?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it)
        }
        // 2) tunggu, 3) tekan Home, 4) tunggu, 5) lanjut ke aplikasi berikutnya
        handler.postDelayed({
            performGlobalAction(GLOBAL_ACTION_HOME)
            handler.postDelayed({ step(pkgs, i + 1, openSec, homeSec, loop) }, homeSec * 1000)
        }, openSec * 1000)
    }
}
