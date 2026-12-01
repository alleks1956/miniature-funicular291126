package com.example.backgroundrecorder

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaCodecList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvZoom: TextView
    private lateinit var seekZoom: SeekBar
    private lateinit var spShutter: Spinner
    private lateinit var spIso: Spinner
    private lateinit var spWb: Spinner
    private lateinit var spBitrate: Spinner
    private lateinit var tvBitrateInfo: TextView
    private lateinit var tvEv: TextView
    private lateinit var seekEv: SeekBar
    private lateinit var tvStartTime: TextView
    private lateinit var tvStopTime: TextView
    private lateinit var btnPickStart: Button
    private lateinit var btnClearStart: Button
    private lateinit var btnPickStop: Button
    private lateinit var btnClearStop: Button
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button

    // Варианты для выпадающих списков: подписи и соответствующие значения
    private val shutterLabels = arrayOf("Авто", "1/30", "1/50", "1/60", "1/100", "1/120", "1/250")
    private val shutterValues = intArrayOf(0, 30, 50, 60, 100, 120, 250)

    private val isoLabels = arrayOf("Авто", "100", "200", "400", "800", "1600", "3200")
    private val isoValues = intArrayOf(0, 100, 200, 400, 800, 1600, 3200)

    private val wbLabels = arrayOf(
        "Дневной свет",
        "Авто (фиксация через 3 с)",
        "Лампа накаливания",
        "Люминесцентная",
        "Облачно"
    )
    private val wbValues = intArrayOf(
        BackgroundVideoService.WB_DAYLIGHT,
        BackgroundVideoService.WB_AUTO,
        BackgroundVideoService.WB_INCANDESCENT,
        BackgroundVideoService.WB_FLUORESCENT,
        BackgroundVideoService.WB_CLOUDY
    )

    // Доступные значения битрейта в Мбит/с (заполняется по возможностям кодека устройства)
    private var bitrateOptions: IntArray = intArrayOf(DEFAULT_BITRATE_MBPS)

    // Выбранные часы и минуты таймеров (null = не задано)
    private var startHour: Int? = null
    private var startMinute: Int? = null
    private var stopHour: Int? = null
    private var stopMinute: Int? = null

    // Для работы нужны только камера и микрофон
    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO
    )

    // Уведомления запрашиваем вместе с остальными, но их отказ запись не блокирует
    private val permissionsToRequest: Array<String> = buildList {
        addAll(requiredPermissions)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasRequiredPermissions()) {
            startRecordingService()
        } else {
            Toast.makeText(
                this,
                "Для работы нужны разрешения на камеру и микрофон",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvZoom = findViewById(R.id.tvZoom)
        seekZoom = findViewById(R.id.seekZoom)
        spShutter = findViewById(R.id.spShutter)
        spIso = findViewById(R.id.spIso)
        spWb = findViewById(R.id.spWb)
        spBitrate = findViewById(R.id.spBitrate)
        tvBitrateInfo = findViewById(R.id.tvBitrateInfo)
        tvEv = findViewById(R.id.tvEv)
        seekEv = findViewById(R.id.seekEv)
        tvStartTime = findViewById(R.id.tvStartTime)
        tvStopTime = findViewById(R.id.tvStopTime)
        btnPickStart = findViewById(R.id.btnPickStart)
        btnClearStart = findViewById(R.id.btnClearStart)
        btnPickStop = findViewById(R.id.btnPickStop)
        btnClearStop = findViewById(R.id.btnClearStop)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)

        // Зум: шаг 0.5×, диапазон от 1.0× до 5.0× (камера сама ограничит максимум)
        seekZoom.progress = prefs.getInt(KEY_ZOOM_PROGRESS, 0)
        updateZoomLabel()
        seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateZoomLabel()
                if (fromUser) prefs.edit().putInt(KEY_ZOOM_PROGRESS, progress).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        setupSpinner(spShutter, shutterLabels, KEY_SHUTTER, 0)
        setupSpinner(spIso, isoLabels, KEY_ISO, 0)
        setupSpinner(spWb, wbLabels, KEY_WB, 0)
        setupBitrateSpinner()

        // Поправка экспозиции: шаг 0.5 EV, диапазон от -3.0 до +3.0
        seekEv.progress = prefs.getInt(KEY_EV_PROGRESS, DEFAULT_EV_PROGRESS)
        updateEvLabel()
        seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateEvLabel()
                if (fromUser) prefs.edit().putInt(KEY_EV_PROGRESS, progress).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnPickStart.setOnClickListener {
            pickTime(startHour, startMinute) { h, m ->
                startHour = h
                startMinute = m
                updateTimerLabels()
            }
        }
        btnClearStart.setOnClickListener {
            startHour = null
            startMinute = null
            updateTimerLabels()
        }
        btnPickStop.setOnClickListener {
            pickTime(stopHour, stopMinute) { h, m ->
                stopHour = h
                stopMinute = m
                updateTimerLabels()
            }
        }
        btnClearStop.setOnClickListener {
            stopHour = null
            stopMinute = null
            updateTimerLabels()
        }

        btnStart.setOnClickListener {
            if (hasRequiredPermissions()) {
                startRecordingService()
            } else {
                permissionLauncher.launch(permissionsToRequest)
            }
        }

        btnStop.setOnClickListener {
            stopRecordingService()
        }

        updateTimerLabels()
    }

    override fun onStart() {
        super.onStart()
        // Сервис сообщает об изменении состояния, интерфейс всегда показывает актуальное
        BackgroundVideoService.onStateChanged = { render() }
        render()
    }

    override fun onStop() {
        BackgroundVideoService.onStateChanged = null
        super.onStop()
    }

    private fun setupSpinner(spinner: Spinner, labels: Array<String>, prefKey: String, defaultIndex: Int) {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinner.adapter = adapter
        spinner.setSelection(prefs.getInt(prefKey, defaultIndex).coerceIn(0, labels.size - 1))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putInt(prefKey, position).apply()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    /** Максимальный битрейт H.264-кодировщика устройства в Мбит/с. */
    private fun maxEncoderBitrateMbps(): Int {
        return try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
                }
                .maxOfOrNull { info ->
                    info.getCapabilitiesForType("video/avc").videoCapabilities.bitrateRange.upper / 1_000_000
                } ?: DEFAULT_BITRATE_MBPS
        } catch (e: Exception) {
            DEFAULT_BITRATE_MBPS
        }
    }

    /** Список битрейтов: от 12 Мбит/с до максимума, который поддерживает кодировщик телефона. */
    private fun setupBitrateSpinner() {
        val maxMbps = maxOf(MIN_BITRATE_MBPS, maxEncoderBitrateMbps())
        val options = BITRATE_STEPS_MBPS.filter { it <= maxMbps }.toMutableList()
        if (options.isEmpty() || maxMbps > options.last()) options.add(maxMbps)
        bitrateOptions = options.toIntArray()

        val labels = bitrateOptions.mapIndexed { index, mbps ->
            if (index == bitrateOptions.lastIndex) "$mbps Мбит/с (макс.)" else "$mbps Мбит/с"
        }.toTypedArray()

        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spBitrate.adapter = adapter

        // Выбор хранится в Мбит/с, поэтому остаётся корректным при смене списка
        val saved = prefs.getInt(KEY_BITRATE_MBPS, DEFAULT_BITRATE_MBPS)
        val index = bitrateOptions.indices.minByOrNull { abs(bitrateOptions[it] - saved) } ?: 0
        spBitrate.setSelection(index)
        updateBitrateInfo()

        spBitrate.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                prefs.edit().putInt(KEY_BITRATE_MBPS, bitrateOptions[position]).apply()
                updateBitrateInfo()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun currentBitrateMbps(): Int {
        return bitrateOptions.getOrElse(spBitrate.selectedItemPosition) { DEFAULT_BITRATE_MBPS }
    }

    /** Оценка объёма и длительности одного файла для выбранного битрейта. */
    private fun updateBitrateInfo() {
        val bitsPerSecond = currentBitrateMbps() * 1_000_000.0 * BITRATE_OVERSHOOT + AUDIO_BITRATE_BPS
        val bytesPerSecond = bitsPerSecond / 8.0
        val gbPerHour = bytesPerSecond * 3600.0 / 1e9
        val minutesPerFile = BackgroundVideoService.SEGMENT_SIZE_BYTES / bytesPerSecond / 60.0
        tvBitrateInfo.text = String.format(
            Locale.US,
            "≈ %.1f ГБ в час, один файл ≈ %.0f мин (паузы между файлами при смене)",
            gbPerHour,
            minutesPerFile
        )
    }

    private fun currentZoom(): Float = ZOOM_MIN + seekZoom.progress * ZOOM_STEP

    private fun currentEv(): Float = (seekEv.progress - EV_ZERO_PROGRESS) * EV_STEP

    private fun updateZoomLabel() {
        tvZoom.text = String.format(Locale.US, "Зум: %.1f×", currentZoom())
    }

    private fun updateEvLabel() {
        tvEv.text = String.format(Locale.US, "Поправка экспозиции: %+.1f EV", currentEv())
    }

    private fun updateTimerLabels() {
        tvStartTime.text = if (startHour != null && startMinute != null) {
            String.format(Locale.US, "Начало: %02d:%02d", startHour, startMinute)
        } else {
            "Начало: сразу"
        }
        tvStopTime.text = if (stopHour != null && stopMinute != null) {
            String.format(Locale.US, "Окончание: %02d:%02d", stopHour, stopMinute)
        } else {
            "Окончание: без ограничения"
        }
    }

    private fun pickTime(hour: Int?, minute: Int?, onPicked: (Int, Int) -> Unit) {
        val now = Calendar.getInstance()
        TimePickerDialog(
            this,
            { _, h, m -> onPicked(h, m) },
            hour ?: now.get(Calendar.HOUR_OF_DAY),
            minute ?: now.get(Calendar.MINUTE),
            true
        ).show()
    }

    /** Ближайший момент с указанными часами и минутами строго после заданного времени. */
    private fun nextOccurrence(hour: Int, minute: Int, after: Long): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = after
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= after) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    private fun render() {
        val running = BackgroundVideoService.isRunning
        val waiting = BackgroundVideoService.isWaiting
        val stopAt = BackgroundVideoService.scheduledStopAt
        val untilText = if (stopAt > 0L) ", до ${BackgroundVideoService.formatMoment(stopAt)}" else ""

        var status = when {
            running && waiting ->
                "Статус: Ожидание старта в ${BackgroundVideoService.formatMoment(BackgroundVideoService.scheduledStartAt)}$untilText"
            running ->
                "Статус: Идет запись (можно свернуть или заблокировать экран)$untilText"
            else ->
                BackgroundVideoService.lastResult ?: "Статус: Ожидание"
        }

        // Фактические значения экспозиции и замечания о неподдерживаемых режимах
        val info = BackgroundVideoService.exposureInfo
        if (running && !waiting && info != null) {
            status += "\n$info"
        }
        tvStatus.text = status

        btnStart.isEnabled = !running
        btnStop.isEnabled = running

        // Пока сервис работает, настройки менять нельзя
        val settingsEnabled = !running
        seekZoom.isEnabled = settingsEnabled
        spShutter.isEnabled = settingsEnabled
        spIso.isEnabled = settingsEnabled
        spWb.isEnabled = settingsEnabled
        spBitrate.isEnabled = settingsEnabled
        seekEv.isEnabled = settingsEnabled
        btnPickStart.isEnabled = settingsEnabled
        btnClearStart.isEnabled = settingsEnabled
        btnPickStop.isEnabled = settingsEnabled
        btnClearStop.isEnabled = settingsEnabled
    }

    private fun hasRequiredPermissions(): Boolean {
        return requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun startRecordingService() {
        val now = System.currentTimeMillis()

        val sh = startHour
        val sm = startMinute
        val startAt = if (sh != null && sm != null) nextOccurrence(sh, sm, now) else 0L

        val eh = stopHour
        val em = stopMinute
        val stopAt = if (eh != null && em != null) {
            nextOccurrence(eh, em, if (startAt > 0L) startAt else now)
        } else {
            0L
        }

        val intent = Intent(this, BackgroundVideoService::class.java)
            .putExtra(BackgroundVideoService.EXTRA_EV, currentEv())
            .putExtra(BackgroundVideoService.EXTRA_ZOOM, currentZoom())
            .putExtra(BackgroundVideoService.EXTRA_SHUTTER_DENOM, shutterValues[spShutter.selectedItemPosition])
            .putExtra(BackgroundVideoService.EXTRA_ISO, isoValues[spIso.selectedItemPosition])
            .putExtra(BackgroundVideoService.EXTRA_WB, wbValues[spWb.selectedItemPosition])
            .putExtra(BackgroundVideoService.EXTRA_BITRATE, currentBitrateMbps() * 1_000_000)
            .putExtra(BackgroundVideoService.EXTRA_START_AT, startAt)
            .putExtra(BackgroundVideoService.EXTRA_STOP_AT, stopAt)
        ContextCompat.startForegroundService(this, intent)

        // Сервис запускается асинхронно, финальное состояние придёт через onStateChanged
        tvStatus.text = "Статус: Запуск..."
        btnStart.isEnabled = false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(
                this,
                "Уведомления отключены: запись не будет видна в шторке",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun stopRecordingService() {
        // Команда остановки: сервис сам дождётся сохранения файла и завершится
        val intent = Intent(this, BackgroundVideoService::class.java)
            .setAction(BackgroundVideoService.ACTION_STOP)
        startService(intent)

        tvStatus.text = "Статус: Сохранение..."
        btnStop.isEnabled = false
    }

    private companion object {
        const val KEY_EV_PROGRESS = "ev_progress"
        const val KEY_ZOOM_PROGRESS = "zoom_progress"
        const val KEY_SHUTTER = "shutter_index"
        const val KEY_ISO = "iso_index"
        const val KEY_WB = "wb_index"
        const val KEY_BITRATE_MBPS = "bitrate_mbps"

        const val EV_STEP = 0.5f
        const val EV_ZERO_PROGRESS = 6      // положение ползунка для 0 EV
        const val DEFAULT_EV_PROGRESS = 5   // -0.5 EV

        const val ZOOM_MIN = 1.0f
        const val ZOOM_STEP = 0.5f

        const val DEFAULT_BITRATE_MBPS = 28
        const val MIN_BITRATE_MBPS = 12
        val BITRATE_STEPS_MBPS = intArrayOf(12, 16, 20, 24, 28, 32, 40, 50, 60, 80, 100, 120)
        const val AUDIO_BITRATE_BPS = 128_000
        // Кодировщик в среднем превышает целевой битрейт примерно на 10% (при 28 Мбит/с файл 4 ГБ набирался за ~17 мин)
        const val BITRATE_OVERSHOOT = 1.1
    }
}
