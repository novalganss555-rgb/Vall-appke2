package com.example.autoswitcher

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.*

class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pm = packageManager
        val apps = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        ).map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != packageName }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }

        val list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_multiple_choice,
                apps.map { it.second }
            )
        }
        fun num(hint: String, def: String) = EditText(this).apply {
            this.hint = hint; setText(def); inputType = InputType.TYPE_CLASS_NUMBER
        }
        val openSec = num("Detik aplikasi dibuka", "10")
        val homeSec = num("Detik jeda di Home", "3")
        val loop = CheckBox(this).apply { text = "Ulangi terus (loop)" }

        fun btn(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t; setOnClickListener { onClick() }
        }
        val bAcc = btn("1. Izin Accessibility") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        val bOvl = btn("2. Izin Overlay") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        val bStart = btn("START") {
            val svc = AutoService.instance
            val chosen = apps.indices.filter { list.isItemChecked(it) }.map { apps[it].first }
            when {
                svc == null -> toast("Aktifkan dulu Accessibility Auto Switcher")
                chosen.isEmpty() -> toast("Pilih minimal 1 aplikasi")
                else -> {
                    svc.startSequence(
                        chosen,
                        openSec.text.toString().toLongOrNull() ?: 10,
                        homeSec.text.toString().toLongOrNull() ?: 3,
                        loop.isChecked
                    )
                    toast("Berjalan: ${chosen.size} aplikasi")
                }
            }
        }
        val bStop = btn("STOP") { AutoService.instance?.stopSequence(); toast("Dihentikan") }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 64, 32, 32)
            addView(bAcc); addView(bOvl)
            addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(openSec); addView(homeSec); addView(loop)
            addView(bStart); addView(bStop)
        }
        setContentView(root)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
