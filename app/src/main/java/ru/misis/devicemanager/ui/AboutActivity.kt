package ru.misis.devicemanager.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.misis.devicemanager.R

class AboutActivity : DeviceActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.aboutToolbar)
            .setNavigationOnClickListener { finish() }

        @Suppress("DEPRECATION")
        val versionName = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        findViewById<TextView>(R.id.aboutVersion).text = getString(R.string.about_version, versionName)
        findViewById<TextView>(R.id.aboutRepository).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(REPOSITORY_URL)))
        }
        findViewById<TextView>(R.id.aboutDevelopers).setOnClickListener { showDevelopers() }
    }

    private fun showDevelopers() {
        val details = TextView(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            textSize = 15f
            setTextColor(ContextCompat.getColor(this@AboutActivity, R.color.text_primary))
            setLinkTextColor(ContextCompat.getColor(this@AboutActivity, R.color.about_link))
            autoLinkMask = Linkify.WEB_URLS
            text = getString(R.string.about_developers_details)
            movementMethod = LinkMovementMethod.getInstance()
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.about_developers_title)
            .setView(details)
            .setPositiveButton(R.string.ok, null)
            .show()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REPOSITORY_URL = "https://github.com/flvmming-twink/Device-Manager"
    }
}
