package com.gfbrowser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.gfbrowser.R

/**
 * First-run ColorOS 15 setup checklist: battery unrestricted, autostart, "don't optimize",
 * lock in recents. Deep-links to the closest system pages where available.
 */
class SetupActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_setup)
        applyGfWindowInsets(findViewById(R.id.setupRoot))
        findViewById<Button>(R.id.setupBattery).setOnClickListener {
            openSafe(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        findViewById<Button>(R.id.setupAppInfo).setOnClickListener {
            openSafe(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        findViewById<Button>(R.id.setupAutoStart).setOnClickListener {
            // ColorOS autostart page — falls back gracefully when the OEM page is absent.
            val oemIntent = Intent().setClassName(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            )
            val oemIntent2 = Intent().setClassName(
                "com.oplus.safecenter",
                "com.oplus.safecenter.permission.startup.StartupAppListActivity",
            )
            if (runCatching { startActivity(oemIntent) }.isFailure &&
                runCatching { startActivity(oemIntent2) }.isFailure
            ) {
                openSafe(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        findViewById<Button>(R.id.setupRecents).setOnClickListener {
            Toast.makeText(this, "हाल के ऐप्स खोलें और यदि विकल्प मिले तो इस ऐप को लॉक करें।", Toast.LENGTH_LONG).show()
        }
        findViewById<Button>(R.id.setupDone).setOnClickListener { finish() }
    }

    private fun openSafe(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, "यह सेटिंग इस फ़ोन पर उपलब्ध नहीं है।", Toast.LENGTH_SHORT).show()
        }
    }
}
