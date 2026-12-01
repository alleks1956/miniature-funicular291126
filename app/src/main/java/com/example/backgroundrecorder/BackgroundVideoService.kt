package com.example.backgroundrecorder

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

class BackgroundVideoService : LifecycleService() {

    companion object {
        const val ACTION_STOP = "com.example.backgroundrecorder.ACTION_STOP"

        // Параметры запуска (передаются из MainActivity)
        const val EXTRA_EV = "extra_ev"                       // Float: поправка экспозиции в EV
        const val EXTRA_START_AT = "extra_start_at"           // Long: время начала в мс (0 или прошлое = сразу)
        const val EXTRA_STOP_AT = "extra_stop_at"             // Long: время окончания в мс (0 = без ограничения)
        const val EXTRA_ZOOM = "extra_zoom"                   // Float: зум, 1.0 = без зума
        const val EXTRA_SHUTTER_DENOM = "extra_shutter_denom" // Int: знаменатель выдержки (50 = 1/50), 0 = авто
        const val EXTRA_ISO = "extra_iso"                     // Int: ISO, 0 = авто
        const val EXTRA_BITRATE = "extra_bitrate"             // Int: целевой битрейт видео, бит/с
        const val EXTRA_WB = "extra_wb"                       // Int: режим баланса белого (WB_*)

        // Режимы баланса белого
        const val WB_AUTO = 0          // авто, фиксируется через 3 секунды
        const val WB_DAYLIGHT = 1
        const val WB_INCANDESCENT = 2
        const val WB_FLUORESCENT = 3
        const val WB_CLOUDY = 4

        const val DEFAULT_EV = -0.5f
        const val DEFAULT_ZOOM = 1.0f
        const val DEFAULT_BITRATE = 28_000_000

        private const val TAG = "VideoService"
        private const val CHANNEL_ID = "video_record_channel"
        private const val NOTIFICATION_ID = 101

        // Запись режется на файлы примерно по 4 ГБ (около 19 минут при 28 Мбит/с)
        const val SEGMENT_SIZE_BYTES = 4_000_000_000L

        // Страховочный лимит wake lock: ожидание старта и запись вместе
        private const val WAKE_LOCK_TIMEOUT_MS = 24 * 60 * 60 * 1000L

        // Время, за которое камера подбирает экспозицию, баланс белого и фокус
        private const val AE_LOCK_DELAY_MS = 3000L

        // Пауза между фиксацией автоэкспозиции и чтением её результата
        private const val READ_RESULT_DELAY_MS = 400L

        // Длительность кадра при 30 к/с (выдержка не может быть длиннее)
        private const val FRAME_DURATION_NS = 33_333_333L

        // Если до начала меньше этого времени, стартуем сразу
        private const val START_NOW_THRESHOLD_MS = 1000L

        // Состояние для интерфейса (всё работает в главном потоке)
        var isRunning: Boolean = false
            private set
        var isWaiting: Boolean = false
            private set
        var scheduledStartAt: Long = 0L
            private set
        var scheduledStopAt: Long = 0L
            private set
        var lastResult: String? = null
            private set

        /** Фактические значения экспозиции и замечания, показываются под статусом. */
        var exposureInfo: String? = null
            private set
        var onStateChanged: ((Boolean) -> Unit)? = null

        /** «ЧЧ:мм» для сегодняшнего времени и «дд.мм ЧЧ:мм» для другого дня. */
        fun formatMoment(timeMs: Long): String {
            val now = Calendar.getInstance()
            val target = Calendar.getInstance().apply { timeInMillis = timeMs }
            val sameDay = now.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
            val pattern = if (sameDay) "HH:mm" else "dd.MM HH:mm"
            return SimpleDateFormat(pattern, Locale.getDefault()).format(timeMs)
        }

        private fun formatShutter(exposureNs: Long): String {
            val denom = (1_000_000_000.0 / exposureNs).roundToInt()
            return if (denom >= 2) "1/$denom с" else String.format(Locale.US, "%.1f с", exposureNs / 1e9)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recording: Recording? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var targetEv = DEFAULT_EV
    private var targetZoom = DEFAULT_ZOOM
    private var shutterDenom = 0
    private var manualIso = 0
    private var wbCode = WB_DAYLIGHT
    private var targetBitrate = DEFAULT_BITRATE

    private var scheduled = false
    private var stopRequested = false
    private var recordedAny = false
    private var errorMessage: String? = null

    // Последняя автоэкспозиция камеры; пишется из потока камеры
    @Volatile private var measuredExposureNs = 0L
    @Volatile private var measuredIso = 0

    override fun onCreate() {
        super.onCreate()
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("Подготовка..."),
            foregroundTypes()
        )
        acquireWakeLock()
        isRunning = true
        isWaiting = false
        scheduledStartAt = 0L
        scheduledStopAt = 0L
        lastResult = null
        exposureInfo = null
        onStateChanged?.invoke(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when {
            intent?.action == ACTION_STOP -> requestStop()
            !scheduled -> {
                scheduled = true
                scheduleFromIntent(intent)
            }
        }
        // Не перезапускаться после убийства процесса: камеру из фона всё равно не открыть
        return START_NOT_STICKY
    }

    private fun scheduleFromIntent(intent: Intent?) {
        val now = System.currentTimeMillis()
        targetEv = intent?.getFloatExtra(EXTRA_EV, DEFAULT_EV) ?: DEFAULT_EV
        targetZoom = intent?.getFloatExtra(EXTRA_ZOOM, DEFAULT_ZOOM) ?: DEFAULT_ZOOM
        shutterDenom = intent?.getIntExtra(EXTRA_SHUTTER_DENOM, 0) ?: 0
        manualIso = intent?.getIntExtra(EXTRA_ISO, 0) ?: 0
        wbCode = intent?.getIntExtra(EXTRA_WB, WB_DAYLIGHT) ?: WB_DAYLIGHT
        targetBitrate = intent?.getIntExtra(EXTRA_BITRATE, DEFAULT_BITRATE) ?: DEFAULT_BITRATE
        val startAt = intent?.getLongExtra(EXTRA_START_AT, 0L) ?: 0L
        val stopAt = intent?.getLongExtra(EXTRA_STOP_AT, 0L) ?: 0L

        scheduledStartAt = startAt
        scheduledStopAt = stopAt

        // Окончание по таймеру: после него запись корректно сохраняется
        if (stopAt > 0L) {
            handler.postDelayed({ requestStop() }, maxOf(0L, stopAt - now))
        }

        val startDelay = startAt - now
        if (startAt > 0L && startDelay > START_NOW_THRESHOLD_MS) {
            // Сервис уже работает как foreground и ждёт времени старта
            isWaiting = true
            updateNotification("Ожидание старта в ${formatMoment(startAt)}")
            handler.postDelayed({ beginRecording() }, startDelay)
            onStateChanged?.invoke(true)
        } else {
            beginRecording()
        }
    }

    private fun beginRecording() {
        if (stopRequested) return
        isWaiting = false
        updateNotification(recordingText())
        onStateChanged?.invoke(true)
        startCameraAndRecord()
    }

    private fun recordingText(): String {
        return if (scheduledStopAt > 0L) {
            "Идет запись видео, до ${formatMoment(scheduledStopAt)}"
        } else {
            "Идет запись видео"
        }
    }

    private fun foregroundTypes(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Фоновая запись видео",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BackgroundVideoService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Запись видео")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Остановить", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Recorder::WakeLock")
        wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    private fun awbModeFor(code: Int): Int = when (code) {
        WB_DAYLIGHT -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        WB_INCANDESCENT -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
        WB_FLUORESCENT -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
        WB_CLOUDY -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
        else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
    }

    private fun addInfo(text: String) {
        exposureInfo = listOfNotNull(exposureInfo, text).joinToString("\n")
        onStateChanged?.invoke(true)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCameraAndRecord() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            if (stopRequested) return@addListener

            try {
                val cameraProvider = cameraProviderFuture.get()

                // Возможности основной камеры
                val cameraInfo = CameraSelector.DEFAULT_BACK_CAMERA
                    .filter(cameraProvider.availableCameraInfos)
                    .firstOrNull()
                val c2Info = cameraInfo?.let { Camera2CameraInfo.from(it) }
                val exposureRange = c2Info?.getCameraCharacteristic(
                    CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE
                )
                val isoRange = c2Info?.getCameraCharacteristic(
                    CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
                )
                val capabilities = c2Info?.getCameraCharacteristic(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
                )
                val awbModes = c2Info?.getCameraCharacteristic(
                    CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES
                )

                val manualSupported = exposureRange != null && isoRange != null &&
                    capabilities?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
                val wantManual = shutterDenom > 0 || manualIso > 0
                val useManual = wantManual && manualSupported
                if (wantManual && !manualSupported) {
                    addInfo("Ручная выдержка и ISO не поддерживаются камерой, используется авто")
                }

                var awbMode = awbModeFor(wbCode)
                var lockAwb = wbCode == WB_AUTO
                if (awbModes != null && !awbModes.contains(awbMode)) {
                    awbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO
                    lockAwb = true
                    addInfo("Выбранный баланс белого не поддерживается, используется авто")
                }

                val qualitySelector = QualitySelector.from(
                    Quality.FHD,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)
                )

                val recorder = Recorder.Builder()
                    .setQualitySelector(qualitySelector)
                    .setTargetVideoEncodingBitRate(targetBitrate)
                    .build()

                val videoCaptureBuilder = VideoCapture.Builder(recorder)

                val camera2Extender = Camera2Interop.Extender(videoCaptureBuilder)
                camera2Extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                    CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ
                )
                camera2Extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                    Range(30, 30)
                )
                camera2Extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AWB_MODE,
                    awbMode
                )
                // Запоминаем экспозицию, подобранную камерой, чтобы потом пересчитать её под ручные значения
                camera2Extender.setSessionCaptureCallback(object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { measuredExposureNs = it }
                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { measuredIso = it }
                    }
                })

                val videoCapture = videoCaptureBuilder.build()

                cameraProvider.unbindAll()
                val camera = cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    videoCapture
                )

                applyZoom(camera)
                applyExposureCompensation(camera)

                val factory = SurfaceOrientedMeteringPointFactory(1.0f, 1.0f)
                val centerPoint = factory.createPoint(0.5f, 0.5f)
                val action = FocusMeteringAction.Builder(
                    centerPoint,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                )
                    .disableAutoCancel()
                    .build()
                camera.cameraControl.startFocusAndMetering(action)

                // Запись с ручной экспозицией стартует после её установки (около 3,5 секунд),
                // иначе первые секунды ролика были бы сняты с плавающей яркостью.
                if (!useManual) startRecording(videoCapture)

                handler.postDelayed({
                    lockExposure(camera, videoCapture, useManual, lockAwb, exposureRange, isoRange)
                }, AE_LOCK_DELAY_MS)

            } catch (exc: Exception) {
                Log.e(TAG, "Ошибка инициализации камеры", exc)
                errorMessage = "не удалось запустить камеру"
                stopSelf()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** Зум ограничивается возможностями камеры. */
    private fun applyZoom(camera: Camera) {
        val state = camera.cameraInfo.zoomState.value
        val minZoom = state?.minZoomRatio ?: 1.0f
        val maxZoom = state?.maxZoomRatio ?: targetZoom
        val zoom = targetZoom.coerceIn(minZoom, maxZoom)
        camera.cameraControl.setZoomRatio(zoom)
        if (zoom < targetZoom) {
            addInfo(String.format(Locale.US, "Зум ограничен камерой: %.1f×", zoom))
        }
    }

    /** Поправка экспозиции в EV переводится в индекс с учётом шага конкретной камеры. */
    private fun applyExposureCompensation(camera: Camera) {
        val state = camera.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return

        val step = state.exposureCompensationStep.toFloat()
        if (step <= 0f) return

        val range = state.exposureCompensationRange
        val index = (targetEv / step).roundToInt().coerceIn(range.lower, range.upper)
        camera.cameraControl.setExposureCompensationIndex(index)
    }

    /** Через 3 секунды фиксируем экспозицию (и баланс белого, если он автоматический). */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun lockExposure(
        camera: Camera,
        videoCapture: VideoCapture<Recorder>,
        useManual: Boolean,
        lockAwb: Boolean,
        exposureRange: Range<Long>?,
        isoRange: Range<Int>?
    ) {
        if (stopRequested) return

        val control = Camera2CameraControl.from(camera.cameraControl)
        val lock = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        if (lockAwb) {
            lock.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        control.addCaptureRequestOptions(lock.build())

        handler.postDelayed({
            applyFinalExposure(control, videoCapture, useManual, exposureRange, isoRange)
        }, READ_RESULT_DELAY_MS)
    }

    /**
     * Автоэкспозиция даёт яркость в виде произведения «выдержка × ISO». Если заданы ручные значения,
     * вторая величина пересчитывается так, чтобы яркость сцены сохранилась.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyFinalExposure(
        control: Camera2CameraControl,
        videoCapture: VideoCapture<Recorder>,
        useManual: Boolean,
        exposureRange: Range<Long>?,
        isoRange: Range<Int>?
    ) {
        if (stopRequested) return

        val baseExposure = measuredExposureNs
        val baseIso = measuredIso
        if (baseExposure <= 0L || baseIso <= 0) {
            Log.w(TAG, "Не удалось прочитать экспозицию камеры")
            if (useManual) {
                addInfo("Не удалось измерить экспозицию, используется авто")
                startRecording(videoCapture)
            }
            return
        }

        if (!useManual || exposureRange == null || isoRange == null) {
            addInfo("Экспозиция: ${formatShutter(baseExposure)}, ISO $baseIso")
            return
        }

        try {
            val total = baseExposure.toDouble() * baseIso
            val minExposure = exposureRange.lower
            val maxExposure = maxOf(minExposure, minOf(exposureRange.upper, FRAME_DURATION_NS))
            var limited = false

            var exposureNs: Long
            var iso: Int
            if (shutterDenom > 0) {
                exposureNs = 1_000_000_000L / shutterDenom
                if (exposureNs !in minExposure..maxExposure) {
                    exposureNs = exposureNs.coerceIn(minExposure, maxExposure)
                    limited = true
                }
                iso = if (manualIso > 0) manualIso else (total / exposureNs).roundToInt()
            } else {
                iso = manualIso
                exposureNs = (total / iso).toLong()
                if (exposureNs !in minExposure..maxExposure) {
                    exposureNs = exposureNs.coerceIn(minExposure, maxExposure)
                    limited = true
                }
            }
            if (iso !in isoRange.lower..isoRange.upper) {
                iso = iso.coerceIn(isoRange.lower, isoRange.upper)
                limited = true
            }

            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_OFF
                )
                .setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
                .setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
                .setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, FRAME_DURATION_NS)
                .build()

            addInfo(
                "Экспозиция вручную: ${formatShutter(exposureNs)}, ISO $iso" +
                    if (limited) " (на пределе возможностей камеры, яркость может отличаться)" else ""
            )

            control.addCaptureRequestOptions(options).addListener({
                if (!stopRequested) startRecording(videoCapture)
            }, ContextCompat.getMainExecutor(this))

        } catch (exc: Exception) {
            Log.e(TAG, "Ошибка установки ручной экспозиции", exc)
            addInfo("Не удалось задать ручную экспозицию, используется авто")
            startRecording(videoCapture)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecording(videoCapture: VideoCapture<Recorder>) {
        val name = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.US)
            .format(System.currentTimeMillis())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_$name")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/BackgroundRecords")
            }
        }

        val mediaStoreOutputOptions = MediaStoreOutputOptions
            .Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(contentValues)
            .setFileSizeLimit(SEGMENT_SIZE_BYTES)
            .build()

        recording = videoCapture.output
            .prepareRecording(this, mediaStoreOutputOptions)
            .withAudioEnabled()
            .start(ContextCompat.getMainExecutor(this)) { recordEvent ->
                handleRecordEvent(videoCapture, recordEvent)
            }
    }

    private fun handleRecordEvent(videoCapture: VideoCapture<Recorder>, event: VideoRecordEvent) {
        when (event) {
            is VideoRecordEvent.Start -> {
                recordedAny = true
                Log.d(TAG, "Запись успешно начата")
            }

            is VideoRecordEvent.Finalize -> {
                recording = null
                val error = event.error

                if (!event.hasError()) {
                    Log.d(TAG, "Видео сохранено: ${event.outputResults.outputUri}")
                    stopSelf()
                } else if (error == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED && !stopRequested) {
                    // Файл достиг лимита и корректно сохранён, продолжаем в новом файле
                    Log.d(TAG, "Достигнут лимит размера, начинаю новый файл")
                    startRecording(videoCapture)
                } else {
                    Log.e(TAG, "Ошибка записи: $error", event.cause)
                    errorMessage = if (error == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE) {
                        "недостаточно места"
                    } else {
                        "код $error"
                    }
                    stopSelf()
                }
            }
        }
    }

    /**
     * Корректная остановка: сначала завершаем запись, а сервис останавливается
     * уже после события Finalize, чтобы MP4 успел сохраниться.
     * Если запись ещё не началась (ожидание таймера или установка экспозиции), сервис просто завершается.
     */
    private fun requestStop() {
        stopRequested = true
        handler.removeCallbacksAndMessages(null)
        val current = recording
        if (current != null) current.stop() else stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // Страховка, если сервис уничтожают без штатной остановки
        recording?.stop()
        recording = null
        if (wakeLock?.isHeld == true) wakeLock?.release()

        isRunning = false
        isWaiting = false
        scheduledStartAt = 0L
        scheduledStopAt = 0L
        exposureInfo = null
        lastResult = when {
            errorMessage != null -> "Статус: Ошибка записи ($errorMessage)"
            recordedAny -> "Статус: Запись сохранена в Movies/BackgroundRecords"
            else -> "Статус: Запись отменена до начала"
        }
        onStateChanged?.invoke(false)

        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }
}
