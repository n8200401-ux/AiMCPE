package com.chesslens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var startBtn: Button
    private lateinit var timeLabel: TextView
    private lateinit var colorGroup: RadioGroup
    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }
        fun text(s: String, size: Float, bold: Boolean = false) = TextView(this).apply {
            text = s; textSize = size; setPadding(0, 0, 0, pad / 2)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            col.addView(this, MATCH_PARENT, WRAP_CONTENT)
        }
        text("♞ ChessLens", 30f, true)
        text("Анализатор шахмат: считывает позицию с экрана, показывает 3 лучших хода (движок Stockfish) и оценивает каждый сделанный ход.", 16f)
        text(
            "Как пользоваться:\n" +
                "1. Нажмите «Запустить» и разрешите показ поверх других окон и запись всего экрана.\n" +
                "2. Откройте шахматное приложение или сайт. Держите панель подсказок вне доски.\n" +
                "3. Выберите ниже, каким цветом играете: подсказки появляются только на ваш ход, а доска считается повёрнутой вашим цветом вниз. В начале новой партии цвет определяется сам.\n" +
                "4. Для нового набора фигур один раз покажите начальную позицию — приложение запомнит, как выглядят фигуры.\n" +
                "5. Стрелки на доске: зелёная — лучший ход, синяя — второй, оранжевая — третий.\n" +
                "6. После каждого хода (вашего и соперника) на доске появляется значок оценки: !! бриллиант, ! отличный, ★ лучший, ✓ превосходно/хорошо, ?! неточность, ? ошибка, ✗ упущенная возможность, ?? зевок. Последние оценки видны и на панели.\n\n" +
                "Кнопки панели: ♔/♚ ваш цвет · ◐ сменить очередь хода, если она определилась неверно · ➤ стрелки вкл/выкл · 📷 сохранить снимок того, что видит приложение · ✕ выход.",
            14f,
        )
        text("Я играю (подсказки только для этого цвета):", 15f, true)
        val group = RadioGroup(this)
        listOf("♔ Белыми", "♚ Чёрными", "♔♚ Оба цвета — подсказки на каждый ход").forEachIndexed { i, label ->
            group.addView(RadioButton(this).apply { id = 100 + i; text = label; textSize = 15f })
        }
        group.setOnCheckedChangeListener { _, id -> prefs.edit().putInt("myColor", id - 100).apply() }
        colorGroup = group
        col.addView(group, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = pad / 2 })
        val rate = CheckBox(this).apply {
            text = "Оценивать ходы (бриллиант, зевок…)"; textSize = 15f
            isChecked = prefs.getBoolean("rateMoves", true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("rateMoves", on).apply() }
        }
        col.addView(rate, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = pad / 2 })
        timeLabel = text("", 15f, true)
        val seek = SeekBar(this).apply {
            max = 9
            progress = prefs.getInt("thinkMs", 1500) / 500 - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    prefs.edit().putInt("thinkMs", (p + 1) * 500).apply(); updateTime()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        col.addView(seek, MATCH_PARENT, WRAP_CONTENT)
        startBtn = Button(this).apply { textSize = 18f; setOnClickListener { toggle() } }
        col.addView(startBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = pad; bottomMargin = pad })
        text(
            "Честная игра: используйте подсказки для разбора своих партий, задач, игры с ботами и обучения. " +
                "Подсказки движка в партиях против живых соперников запрещены правилами шахматных площадок и ведут к блокировке аккаунта.",
            13f,
        ).alpha = 0.7f
        text("Версия 1.4 · движок Stockfish 19 (stockfish.js, GPLv3).", 12f).apply { alpha = 0.6f; gravity = Gravity.CENTER }
        setContentView(ScrollView(this).apply { addView(col) })
        updateTime()
    }

    private fun updateTime() {
        timeLabel.text = "Время анализа на ход: %.1f с".format(prefs.getInt("thinkMs", 1500) / 1000f)
    }

    override fun onResume() {
        super.onResume()
        startBtn.text = if (OverlayService.running) "Остановить" else "Запустить"
        colorGroup.check(100 + prefs.getInt("myColor", 0))
    }

    private fun toggle() {
        if (OverlayService.running) {
            stopService(Intent(this, OverlayService::class.java))
            startBtn.text = "Запустить"
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разрешите показ поверх других приложений и нажмите «Запустить» ещё раз", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            return
        }
        askCapture()
    }

    private fun askCapture() {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Android 14+: ask for the whole screen right away — capturing a single app gives black frames
        // as soon as another app is on screen
        val intent = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(intent, 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // the notification is optional — continue either way
        if (requestCode == 2) askCapture()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != 1) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "Без доступа к экрану анализ невозможен", Toast.LENGTH_LONG).show()
            return
        }
        startForegroundService(
            Intent(this, OverlayService::class.java).putExtra("code", resultCode).putExtra("data", data),
        )
        startBtn.text = "Остановить"
        moveTaskToBack(true)
    }
}
