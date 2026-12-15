package com.ytsaver.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

/** 앱을 처음 켠 사람에게 보여주는 안내 세 장. [저장 메뉴] → [사용법 다시 보기]로 다시 볼 수 있다. */
class GuideActivity : AppCompatActivity() {
    private lateinit var prefs: Prefs
    private lateinit var pages: List<View>
    private lateinit var btnPrev: MaterialButton
    private lateinit var btnNext: MaterialButton
    private var page = 0

    private val notif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        // 전에 거절해서 물어보는 창이 안 뜨면 설정 화면에서 켜야 한다
        if (!ok && Build.VERSION.SDK_INT >= 33 && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            if (askedBefore) openNotifSettings()
        }
        askedBefore = true
        refresh()
    }
    private var askedBefore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_guide)
        prefs = Prefs.get(this)
        edgeToEdge(findViewById(R.id.root), null)
        pages = listOf(findViewById(R.id.page1), findViewById(R.id.page2), findViewById(R.id.page3))
        btnPrev = findViewById(R.id.btnPrev)
        btnNext = findViewById(R.id.btnNext)
        page = savedInstanceState?.getInt("page") ?: 0
        askedBefore = prefs.askedNotif

        findViewById<MaterialButton>(R.id.btnSkip).apply {
            if (prefs.guideDone) text = "닫기"
            setOnClickListener { done(null) }
        }
        btnPrev.setOnClickListener { show(page - 1) }
        btnNext.setOnClickListener { show(page + 1) }

        for ((q, card) in cards()) card.setOnClickListener { prefs.quality = q; refresh() }
        for ((q, id) in listOf("720" to R.id.hint720, "1080" to R.id.hint1080, "2160" to R.id.hint2160)) {
            findViewById<TextView>(id).text = when (q) {
                "720" -> "휴대폰에서 보기 딱 좋아요. 10분에 약 ${Prefs.tenMinutes(q)}"
                "1080" -> "1080p · 10분에 약 ${Prefs.tenMinutes(q)}"
                else -> "4K · 용량이 아주 커요. 10분에 약 ${Prefs.tenMinutes(q)}"
            }
        }
        findViewById<View>(R.id.btnBattery).setOnClickListener { Battery.request(this) }
        findViewById<View>(R.id.btnNotif).setOnClickListener {
            prefs.askedNotif = true
            if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        findViewById<View>(R.id.startBatch).setOnClickListener { done(BATCH) }
        findViewById<View>(R.id.startBrowse).setOnClickListener { done(null) }
        findViewById<View>(R.id.btnImport).apply {
            isVisible = Importer.places(context).isNotEmpty()
            setOnClickListener { done(IMPORT) }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (page > 0) show(page - 1) else done(null)
            }
        })
        Words.keepAll(findViewById(R.id.root))
        show(page)
    }

    private fun cards() = listOf(
        "720" to findViewById<MaterialCardView>(R.id.pick720),
        "1080" to findViewById(R.id.pick1080),
        "2160" to findViewById(R.id.pick2160),
    )

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("page", page)
    }

    override fun onResume() {
        super.onResume()
        refresh()   // 설정 화면에서 허용하고 돌아왔을 때
    }

    private fun show(n: Int) {
        page = n.coerceIn(0, pages.lastIndex)
        pages.forEachIndexed { i, v -> v.isVisible = i == page }
        btnPrev.isVisible = page > 0
        btnNext.isVisible = page < pages.lastIndex
        btnNext.text = "다음 (${page + 1}/${pages.size})"
        refresh()
    }

    private fun refresh() {
        for ((q, card) in cards()) {
            val on = prefs.quality == q
            card.strokeWidth = resources.displayMetrics.density.let { if (on) (2.5f * it).toInt() else it.toInt() }
            card.strokeColor = ContextCompat.getColor(this, if (on) R.color.brand else R.color.ui_line)
            card.isSelected = on
        }
        val battery = Battery.exempt(this)
        val notifOk = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        allowed(R.id.btnBattery, battery)
        allowed(R.id.btnNotif, notifOk)
        findViewById<View>(R.id.rowNotif).isVisible = Build.VERSION.SDK_INT >= 33
    }

    private fun allowed(id: Int, ok: Boolean) = findViewById<MaterialButton>(id).run {
        isEnabled = !ok
        text = if (ok) "허용됨 ✓" else "허용"
    }

    private fun openNotifSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun done(choice: String?) {
        prefs.guideDone = true
        setResult(RESULT_OK, Intent().putExtra(CHOICE, choice))
        finish()
    }

    companion object {
        const val CHOICE = "choice"
        const val BATCH = "batch"
        const val IMPORT = "import"
    }
}
