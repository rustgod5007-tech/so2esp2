package com.venice.so2esp

import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView

    private val capture =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK && res.data != null) {
                val i = Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_START
                    putExtra(OverlayService.EXTRA_CODE, res.resultCode)
                    putExtra(OverlayService.EXTRA_DATA, res.data)
                }
                ContextCompat.startForegroundService(this, i)
                status.text = "ESP включён. Запускаю игру…"
                launchGame()
            } else status.text = "Доступ к экрану не выдан"
        }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        status = TextView(this).apply { text = "Готов" }

        val start = Button(this).apply {
            text = "ВКЛ ESP + ИГРА"
            setOnClickListener { begin() }
        }
        val stop = Button(this).apply {
            text = "ВЫКЛ ESP"
            setOnClickListener {
                startService(Intent(this@MainActivity, OverlayService::class.java)
                    .setAction(OverlayService.ACTION_STOP))
                status.text = "Выключено"
            }
        }

        root.addView(start); root.addView(stop); root.addView(status)
        setContentView(root)

        if (android.os.Build.VERSION.SDK_INT >= 33)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onResume() {
        super.onResume()
        val f = File(filesDir, "last.txt")
        if (f.exists() && f.length() > 0) status.text = f.readText().takeLast(700)
    }

    private fun begin() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
            status.text = "Разреши «Поверх других приложений», потом вернись и нажми снова"
            return
        }
        try { File(filesDir, "last.txt").writeText("") } catch (_: Throwable) {}
        val mpm = getSystemService(MediaProjectionManager::class.java)
        capture.launch(mpm.createScreenCaptureIntent())
    }

    private fun launchGame() {
        val direct = packageManager.getLaunchIntentForPackage("com.axlebolt.standoff2")
        if (direct != null) { startActivity(direct); return }

        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        for (ri in packageManager.queryIntentActivities(main, 0)) {
            val p = ri.activityInfo.packageName.lowercase()
            if (p.contains("standoff") || p.contains("axlebolt")) {
                startActivity(Intent(main).setClassName(
                    ri.activityInfo.packageName, ri.activityInfo.name))
                return
            }
        }
        startActivity(Intent(Intent.ACTION_VIEW,
            Uri.parse("https://play.google.com/store/apps/details?id=com.axlebolt.standoff2")))
    }
}
