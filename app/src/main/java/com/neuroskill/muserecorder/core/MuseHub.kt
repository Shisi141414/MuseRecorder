package com.neuroskill.muserecorder.core

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import com.neuroskill.muserecorder.R
import com.neuroskill.muserecorder.ble.Capabilities
import com.neuroskill.muserecorder.ble.ConnState
import com.neuroskill.muserecorder.ble.ConnStatus
import com.neuroskill.muserecorder.ble.DeviceInfo
import com.neuroskill.muserecorder.ble.LogKind
import com.neuroskill.muserecorder.ble.MuseBle
import com.neuroskill.muserecorder.ble.MuseProtocol
import com.neuroskill.muserecorder.ble.ScanItem
import com.neuroskill.muserecorder.util.Locales
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级中心枢纽：持有 BLE 客户端、记录器与全部 UI 状态流。
 * 前台服务与 Activity 共享该单例，Activity 被回收不影响采集。
 */
object MuseHub {

    private const val TAG = "MuseHub"

    /** 断得这么久以内（被系统结束后）重启，才自动恢复连接 */
    private const val HEARTBEAT_S = 15
    private const val RESUME_WINDOW_MS = 10 * 60 * 1000L

    lateinit var appContext: Context
        private set
    lateinit var prefs: Prefs
        private set

    /** 协程异常不致崩溃，且全部落盘（CrashReporter） */
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> CrashReporter.logCoroutineError(e) },
    )

    val conn = MutableStateFlow(ConnState())
    val scanItems = MutableStateFlow<List<ScanItem>>(emptyList())
    val battery = MutableStateFlow(-1)
    val telemetry = MutableStateFlow<MuseProtocol.Telemetry?>(null)
    val deviceInfo = MutableStateFlow<DeviceInfo?>(null)
    val caps = MutableStateFlow<Capabilities?>(null)
    val errors = MutableStateFlow<String?>(null)

    /** 最近一次读取的 RSSI（dBm），未知为 Int.MIN_VALUE */
    val rssi = MutableStateFlow(Int.MIN_VALUE)

    /**
     * 连接日志：内存保留最近 400 条，同时落盘，重启后读回（见 [ConnectionLog]）。
     * UI 展示最新在前。
     */
    data class LogLine(val time: String, val text: String, val kind: LogKind)

    val logLines = MutableStateFlow<List<LogLine>>(emptyList())

    /** 读回上次的记录、写下这次启动的标记之后才完成；「恢复连接」的日志等它，保证先后顺序 */
    private val logReady = CompletableDeferred<Unit>()

    /** 启动标记写下之前产生的日志先攒在这里，之后按原顺序补在标记后面（免得排到标记前面去） */
    private val earlyLines = ArrayList<LogLine>()
    @Volatile private var logStarted = false

    fun pushLog(line: String, kind: LogKind = LogKind.INFO) {
        val entry = LogLine(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()), line, kind)
        synchronized(earlyLines) {
            if (!logStarted) {
                earlyLines.add(entry)
                return
            }
        }
        publish(entry)
    }

    private fun publish(entry: LogLine) {
        logLines.value = ConnectionLog.add(entry)
        if (appContextSet && entry.kind != LogKind.INFO) ConnectionLog.saveSoon(appContext, scope)
    }

    /** 上次运行带着「保持连接」被意外结束的时刻（0 = 没有） */
    private var interruptedAtMs = 0L

    /** 进程重启后是否应当恢复连接（上次被意外结束且就在不久前） */
    private var resumePending = false

    /** 启动时是否满足恢复条件（恢复与否都不再变，只用于决定写哪条启动日志） */
    private var resumeEligible = false

    private var inForeground = true

    /** 按应用语言取字符串 */
    private fun txt(id: Int, vararg args: Any): String =
        Locales.ctx(appContext).getString(id, *args)

    private fun hms(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    class QualityState(val levels: IntArray = IntArray(4) { -1 }, val headbandOn: Boolean = false)
    val quality = MutableStateFlow(QualityState())

    class StreamStats(
        val eegRate: Float = 0f,
        val accRate: Float = 0f,
        val gyroRate: Float = 0f,
        val ppgRate: Float = 0f,
        val opticsRate: Float = 0f,
    )

    val stats = MutableStateFlow(StreamStats())

    val recorder: CsvRecorder by lazy { CsvRecorder(appContext) }

    // ---------------- 当前事件（v1.6.0） ----------------

    /** 事件旁路文件（随记录会话开合）；惰性初始化，避免对象加载时访问未就绪的 appContext */
    val eventFileStore: EventFileStore by lazy { EventFileStore(appContext) }

    /** 事件表的打开、写入、关闭都排到这一个单线程调度器上，按先后顺序执行（先写完，再关） */
    private val eventIO = Dispatchers.IO.limitedParallelism(1)

    /** 正在记录的脑电文件名；记录出错停下后保留到事件收尾结束，让那一刻收尾的事件仍写进这次记录的事件表 */
    @Volatile private var recordingFile: String? = null

    /** 事件收尾时该写进哪张脑电记录的事件表（null = 独立的事件表） */
    private val eventTarget: String?
        get() = recordingFile ?: if (recorder.isRecording) recorder.state.value?.fileName else null

    /** 当前事件跟踪：随时可选/开始/结束；脑电记录开始时已选的事件自动开始，结束时进行中的事件自动结束 */
    val tracker = EventTracker(
        clock = { System.currentTimeMillis() },
        onClosed = { rec ->
            // 在收尾的这一刻就定下写进哪张表（之后再异步落盘），免得轮到落盘时记录已经关了
            val target = eventTarget
            scope.launch(eventIO) { writeEventRecord(rec, target) }
        },
        isRecording = { recorder.isRecording },
    )

    /**
     * 事件落盘：按需打开事件表——
     *  - 记录中 → <脑电记录名>_events.csv（与该次脑电同组）
     *  - 非记录中 → 独立 Events_<时间>_events.csv
     */
    private fun writeEventRecord(rec: EventRecord, recordingName: String?) {
        try {
            if (!eventFileStore.isOpen) {
                val name = recordingName ?: ("Events_" +
                    java.text.SimpleDateFormat("yyyy-MM-dd_HH.mm", Locale.US)
                        .format(java.util.Date(rec.startMs)) + ".csv")
                if (!eventFileStore.open(name)) return
                tracker.sessionEvents.value = emptyList()
            }
            eventFileStore.write(rec)
        } catch (_: Exception) {
        }
    }

    /** 关闭当前事件表（无进行中事件时） */
    fun closeEventFileIfIdle() {
        if (tracker.active.value == null && eventFileStore.isOpen) {
            scope.launch(eventIO) { eventFileStore.close() }
        }
    }

    /** 事件预设（首次读取按语言注入默认值） */
    fun defaultEventPresets(): List<String> =
        if (Locale.getDefault().language == "zh") {
            listOf("闭眼静息", "睁眼静息", "心算任务", "观看视频", "阅读")
        } else {
            listOf("Eyes closed rest", "Eyes open rest", "Mental arithmetic", "Watching video", "Reading")
        }

    fun eventPresets(): List<String> = prefs.eventPresets(defaultEventPresets())

    fun setEventPresets(list: List<String>) = prefs.setEventPresets(list)

    fun selectEvent(name: String?) {
        if (name != null) {
            tracker.select(name)
            prefs.lastEventName = name
        }
    }

    /** 波形环形缓冲（4 通道 × 8 秒） */
    class WaveBuffer(val channels: Int, val capacity: Int) {
        val data = Array(channels) { FloatArray(capacity) }
        var writePos = 0
            private set
        var total = 0L
            private set

        @Synchronized
        fun write(batch: Array<FloatArray>) {
            val ch = minOf(batch.size, channels)
            for (i in batch[0].indices) {
                for (c in 0 until ch) data[c][writePos] = batch[c][i]
                writePos = (writePos + 1) % capacity
                total++
            }
        }

        /** 按时间顺序拷出最近 [n] 个样本到 out[ch][i]；返回实际数量 */
        @Synchronized
        fun copyOut(n: Int, out: Array<FloatArray>): Int {
            val count = minOf(n, total.toInt(), capacity)
            var start = (writePos - count + capacity) % capacity
            for (i in 0 until count) {
                for (c in 0 until channels) out[c][i] = data[c][start]
                start = (start + 1) % capacity
            }
            return count
        }
    }

    val wave = WaveBuffer(4, 2048)
    val displayAcc = MutableStateFlow<FloatArray?>(null)

    private val eegCount = AtomicLong()
    private val accCount = AtomicLong()
    private val gyroCount = AtomicLong()
    private val ppgCount = AtomicLong()
    private val opticsCount = AtomicLong()

    val ble: MuseBle by lazy {
        MuseBle(appContext, listener).also { b ->
            b.wantAccel = prefs.recordAccel
            b.wantGyro = prefs.recordGyro
            b.wantPpg = prefs.recordPpg
            b.preset = prefs.preset.takeIf { it.isNotBlank() }
            b.lowLatency = prefs.lowLatency
            b.lightOff = prefs.lightOff
        }
    }

    private var qualityEst: QualityEstimator? = null
    private var appContextSet = false

    /** 中心是否已经初始化。进程可能只是被一条蓝牙开关广播拉起（例如开机时蓝牙自动打开），这时没有连接可处理 */
    val isInitialized: Boolean get() = appContextSet

    private val btStateReceiver = BluetoothStateReceiver()

    fun init(context: Context) {
        if (appContextSet) return
        appContext = context.applicationContext
        prefs = Prefs(appContext)
        appContextSet = true
        CrashReporter.install(appContext)

        // 手机蓝牙开关：新系统只把这条广播发给运行时注册的接收器，清单里声明的那个收不到
        // （系统日志里是 skipped by policy）。进程活着期间动态注册一个：蓝牙一关就立刻收掉手里的连接，
        // 一开就立刻继续重连，不用等看门狗或下一轮定时
        try {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(btStateReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(btStateReceiver, filter)
            }
        } catch (e: Exception) {
            Log.w(TAG, "register bluetooth state receiver failed", e)
        }

        // 上次运行是否带着「保持连接」被意外结束（例如系统清理了后台）
        if (prefs.wantConnected) {
            interruptedAtMs = prefs.lastAliveMs
            resumePending = prefs.autoReconnect && prefs.lastDeviceAddress.isNotBlank() &&
                System.currentTimeMillis() - prefs.lastAliveMs in 0..RESUME_WINDOW_MS
            resumeEligible = resumePending
            prefs.wantConnected = false        // 真要恢复时会重新置位
        }
        ble.onWantChanged = { want ->
            try {
                prefs.wantConnected = want
                if (want) prefs.lastAliveMs = System.currentTimeMillis()
            } catch (_: Exception) {
            }
        }
        ble.autoReconnect = prefs.autoReconnect
        // 头环换了蓝牙地址：保存的「上次设备」也跟着换，否则下次一点连接还是用旧地址
        ble.onAddressChanged = { old, new ->
            try {
                if (prefs.lastDeviceAddress.equals(old, ignoreCase = true)) prefs.lastDeviceAddress = new
            } catch (_: Exception) {
            }
        }

        // 连接日志：先读回上次留下的记录，再写下这次启动的标记。
        // 无论读回是否顺利，都要把「攒着的日志」放出来，否则日志框会一直空白
        scope.launch {
            try {
                val older = withContext(Dispatchers.IO) {
                    try { ConnectionLog.load(appContext) } catch (e: Exception) { emptyList() }
                }
                ConnectionLog.prepend(older)
                val version = try {
                    appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: "?"
                } catch (_: Exception) {
                    "?"
                }
                val now = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                publish(LogLine(now, txt(R.string.log_app_start_fmt, hms(System.currentTimeMillis()), version), LogKind.INFO))
                CrashReporter.lastCrashName(appContext)?.let { name ->
                    publish(LogLine(now, txt(R.string.log_last_crash_fmt, name), LogKind.ERROR))
                }
                if (!resumeEligible && interruptedAtMs > 0) {
                    publish(LogLine(now, txt(R.string.log_interrupted_fmt, hms(interruptedAtMs)), LogKind.WARN))
                }
            } catch (e: Exception) {
                Log.w(TAG, "restore connection log failed", e)
            } finally {
                // 标记写完了：把此前攒下的日志按原顺序接在后面
                val early = synchronized(earlyLines) {
                    val copy = earlyLines.toList()
                    earlyLines.clear()
                    logStarted = true
                    copy
                }
                for (e in early) publish(e)
                logReady.complete(Unit)
            }
        }
        // 周期落盘
        scope.launch {
            while (isActive) {
                delay(3000)
                withContext(Dispatchers.IO) { ConnectionLog.flush(appContext) }
            }
        }

        // 重启后恢复上次选择的事件为「已选」态（避免回到灰色未选择）
        tracker.selectedName.value = prefs.lastEventName.takeIf { it.isNotBlank() }
        qualityEst = QualityEstimator { levels, headOn ->
            quality.value = QualityState(levels.copyOf(), headOn)
            recorder.setHsi(levels)
        }
        recorder.onFatal = { msg ->
            ble.recording = false
            errors.value = msg
            pushLog(msg, LogKind.ERROR)
            // 记录出错停下：进行中的事件一并结束（保持「已选」），不弹备注框
            tracker.closeCurrent()
            recordingFile = null
            closeEventFileIfIdle()
        }
        // 状态联动：断开/恢复时写入标记。
        // 重连成功之前状态会先经过「已连接（配置中）」，只看上一个状态会漏掉「已恢复」，
        // 所以用「哪个录制文件里写过断线标记」记住这盘录制断过线（换了文件就不再补写）
        scope.launch {
            var prev: ConnStatus? = null
            var droppedIn: String? = null
            conn.collect { s ->
                if (s.status != prev) {
                    val file = if (recorder.isRecording) recorder.state.value?.fileName else null
                    when (s.status) {
                        ConnStatus.RECONNECTING, ConnStatus.CONNECTING ->
                            if (file != null && prev == ConnStatus.STREAMING) {
                                recorder.addMarker("BLE_Disconnected")
                                droppedIn = file
                            }
                        ConnStatus.STREAMING -> {
                            if (file != null && file == droppedIn) recorder.addMarker("BLE_Reconnected")
                            droppedIn = null
                        }
                        else -> {}
                    }
                    prev = s.status
                }
            }
        }
        // 速率统计；顺带同步「是否在录制」并给「保持连接」打心跳
        // （心跳用于判断 App 是不是被系统在连接途中结束的）
        scope.launch {
            var tick = 0
            while (isActive) {
                val e0 = eegCount.get(); val a0 = accCount.get()
                val g0 = gyroCount.get(); val p0 = ppgCount.get(); val o0 = opticsCount.get()
                delay(1000)
                stats.value = StreamStats(
                    eegRate = (eegCount.get() - e0).toFloat(),
                    accRate = (accCount.get() - a0).toFloat(),
                    gyroRate = (gyroCount.get() - g0).toFloat(),
                    ppgRate = (ppgCount.get() - p0).toFloat(),
                    opticsRate = (opticsCount.get() - o0).toFloat(),
                )
                ble.recording = recorder.isRecording
                if (ble.wantsConnection && ++tick >= HEARTBEAT_S) {
                    tick = 0
                    prefs.lastAliveMs = System.currentTimeMillis()
                }
            }
        }

        // 服务被系统重新拉起而进程是新的：这里就得恢复连接。前台服务一启动就会看状态，
        // 看到空闲会立刻自行退出，所以不能等到 onStartCommand
        if (resumePending && context is RecordingService) maybeResumeAfterRestart(fromService = true)
    }

    /** 被系统结束后重启：若上次是带着连接被中断的，自动接着连 */
    fun maybeResumeAfterRestart(fromService: Boolean) {
        if (!resumePending) return
        resumePending = false
        val address = prefs.lastDeviceAddress
        val name = prefs.lastDeviceName
        if (!prefs.autoReconnect || address.isBlank() || !ble.hasConnectPermission()) return
        scope.launch {
            logReady.await()
            pushLog(txt(R.string.log_resume_after_kill_fmt, hms(interruptedAtMs)), LogKind.WARN)
        }
        if (!fromService) startService()
        ble.connect(scope, address, name, justScanned = false)
    }

    /** 界面进出前台（锁屏、切到别的应用）；只在状态变化时记一条，便于对照断线时刻 */
    fun onAppForeground(foreground: Boolean) {
        if (foreground == inForeground) return
        inForeground = foreground
        pushLog(txt(if (foreground) R.string.log_app_foreground else R.string.log_app_background))
    }

    // ---------------- 对外操作 ----------------

    fun startScan(deep: Boolean): Boolean {
        val ok = ble.startScan(scope, deep)
        if (ok) {
            scope.launch {
                while (conn.value.status == ConnStatus.SCANNING) {
                    scanItems.value = synchronized(ble.scanResults) { ble.scanResults.values.toList() }
                        .sortedByDescending { it.rssi }
                    delay(300)
                }
                scanItems.value = synchronized(ble.scanResults) { ble.scanResults.values.toList() }
                    .sortedByDescending { it.rssi }
            }
        }
        return ok
    }

    fun stopScan() = ble.stopScan()

    fun connect(item: ScanItem) {
        prefs.lastDeviceName = item.name ?: ""
        prefs.lastDeviceAddress = item.address
        startService()
        ble.connect(scope, item.address, item.name)
    }

    fun connectAddress(address: String, name: String?) {
        prefs.lastDeviceName = name ?: ""
        prefs.lastDeviceAddress = address
        startService()
        ble.connect(scope, address, name, justScanned = false)
    }

    fun disconnect() {
        prefs.wantConnected = false
        if (recorder.isRecording) {
            scope.launch {
                recorder.addMarker("RecordingStopped_Disconnect")
                ble.disconnect()          // 先停连接：免得收尾的这几秒里恰好断线、又触发一轮重连
                stopRecordingInternal()
            }
        } else {
            ble.disconnect()
        }
    }

    /** 手机蓝牙被关闭 / 恢复：连接意愿不变，蓝牙层自己等待并继续重连 */
    fun onBluetoothOff() = ble.onBluetoothOff()

    fun onBluetoothOn() = ble.onBluetoothOn()

    fun applyPrefsToBle() {
        ble.wantAccel = prefs.recordAccel
        ble.wantGyro = prefs.recordGyro
        ble.wantPpg = prefs.recordPpg
        ble.preset = prefs.preset.takeIf { it.isNotBlank() }
        ble.lowLatency = prefs.lowLatency
        ble.lightOff = prefs.lightOff
    }

    fun startRecording(): Boolean {
        if (!recorder.isRecording) {
            val c = caps.value
            val columns = CsvRecorder.Columns(
                aux = c == null || conn.value.protocol == com.neuroskill.muserecorder.ble.Protocol.LEGACY,
                accel = prefs.recordAccel && (c?.accel ?: false),
                gyro = prefs.recordGyro && (c?.gyro ?: false),
                optics = prefs.recordPpg && (c?.optics ?: false),
                ppg = prefs.recordPpg && (c?.ppg ?: false),
            )
            val name = recorder.start(scope, columns, prefs.filePrefix)
            if (name == null) {
                errors.value = Locales.ctx(appContext).getString(R.string.err_record_file)
                return false
            }
            ble.recording = true
            recorder.setBattery(battery.value)
            recordingFile = name
            startService()
            // 开始新脑电记录：关闭独立事件表，后续事件将落入本次记录的事件表
            if (eventFileStore.isOpen) {
                scope.launch(eventIO) { eventFileStore.close() }
            }
            // 已选的事件跟着脑电记录一起开始（还没选事件就不动）
            tracker.start()
        }
        return true
    }

    suspend fun stopRecording() {
        stopRecordingInternal()
    }

    /** 停止脑电记录（页面上点「停止」、通知栏「停止记录」、断开连接都走这里） */
    private suspend fun stopRecordingInternal() {
        // 进行中的事件跟着脑电记录一起结束，并保持「已选」。
        // 要赶在录制文件关掉之前收尾，这一条才会写进本次记录的事件表
        tracker.closeCurrent()
        recordingFile = null
        recorder.stop()
        ble.recording = false
        closeEventFileIfIdle()
    }

    fun addMarker(label: String) {
        if (recorder.isRecording) recorder.addMarker(label)
    }

    private fun startService() {
        try {
            val intent = Intent(appContext, RecordingService::class.java)
            appContext.startForegroundService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "startService", e)
        }
    }

    fun maybeStopService() {
        if (!recorder.isRecording && conn.value.status.let {
                it == ConnStatus.DISCONNECTED || it == ConnStatus.IDLE
            }
        ) {
            try {
                appContext.stopService(Intent(appContext, RecordingService::class.java))
            } catch (_: Exception) {}
        }
    }

    // ---------------- BLE 回调 ----------------

    private val listener = object : MuseBle.Listener {
        private var lastLoggedStatus: ConnStatus? = null

        /** 本地化字符串 */
        private fun s(id: Int, vararg args: Any): String =
            Locales.ctx(appContext).getString(id, *args)

        override fun onState(state: ConnState) {
            conn.value = state
            if (state.status == ConnStatus.STREAMING) errors.value = null      // 数据恢复：清掉之前的出错提示
            if (state.status != lastLoggedStatus) {
                lastLoggedStatus = state.status
                if (state.status == ConnStatus.STREAMING) {
                    pushLog(s(R.string.log_streaming_ok), LogKind.OK)
                } else if (state.status != ConnStatus.IDLE) {
                    val kind = when (state.status) {
                        ConnStatus.DISCONNECTED -> LogKind.ERROR
                        ConnStatus.SCANNING, ConnStatus.CONNECTING,
                        ConnStatus.CONNECTED, ConnStatus.RECONNECTING -> LogKind.WARN
                        else -> LogKind.INFO
                    }
                    val nameRes = when (state.status) {
                        ConnStatus.SCANNING -> R.string.status_scanning
                        ConnStatus.CONNECTING -> R.string.status_connecting
                        ConnStatus.CONNECTED -> R.string.status_connected
                        ConnStatus.STREAMING -> R.string.status_streaming
                        ConnStatus.RECONNECTING -> R.string.status_reconnecting
                        ConnStatus.DISCONNECTED -> R.string.status_disconnected
                        else -> R.string.status_idle
                    }
                    // 「重连中（第 N 次）」要带上次数；占位符没参数会直接抛异常
                    val name = if (state.status == ConnStatus.RECONNECTING) {
                        s(R.string.status_reconnecting, maxOf(state.attempt, 1))
                    } else {
                        s(nameRes)
                    }
                    val text = s(R.string.log_state_fmt, name) +
                        (state.message?.let { " · $it" } ?: "")
                    pushLog(text, kind)
                }
            }
        }

        override fun onEeg(batch: MuseProtocol.SampleBatch, auxIncluded: Boolean) {
            eegCount.addAndGet(batch.ts.size.toLong())
            wave.write(batch.data)
            qualityEst?.feed(batch.data)
            if (recorder.isRecording) {
                recorder.offer(
                    CsvRecorder.Event.Eeg(
                        batch.ts,
                        if (auxIncluded) batch.data
                        else com.neuroskill.muserecorder.ble.MuseProtocol.takeChannels(batch.data, 4),
                    )
                )
            }
        }

        override fun onAcc(batch: MuseProtocol.SampleBatch) {
            accCount.addAndGet(batch.ts.size.toLong())
            displayAcc.value = FloatArray(3) { batch.data[it].lastOrNull() ?: Float.NaN }
            if (recorder.isRecording) {
                recorder.offer(CsvRecorder.Event.Acc(FloatArray(3) { batch.data[it].lastOrNull() ?: Float.NaN }))
            }
        }

        override fun onGyro(batch: MuseProtocol.SampleBatch) {
            gyroCount.addAndGet(batch.ts.size.toLong())
            if (recorder.isRecording) {
                recorder.offer(CsvRecorder.Event.Gyro(FloatArray(3) { batch.data[it].lastOrNull() ?: Float.NaN }))
            }
        }

        override fun onPpg(batch: MuseProtocol.SampleBatch) {
            ppgCount.addAndGet(batch.ts.size.toLong())
            if (recorder.isRecording) {
                recorder.offer(CsvRecorder.Event.Ppg(FloatArray(3) { batch.data[it].lastOrNull() ?: Float.NaN }))
            }
        }

        override fun onOptics(batch: MuseProtocol.SampleBatch) {
            opticsCount.addAndGet(batch.ts.size.toLong())
            if (recorder.isRecording) {
                recorder.offer(
                    CsvRecorder.Event.Optics(
                        FloatArray(16) { i -> batch.data.getOrNull(i)?.lastOrNull() ?: Float.NaN },
                    )
                )
            }
        }

        override fun onBattery(percent: Int) {
            battery.value = percent
            recorder.setBattery(percent)
        }

        override fun onTelemetry(t: MuseProtocol.Telemetry) {
            telemetry.value = t
            if (t.batteryPercent in 0f..100f) {
                battery.value = t.batteryPercent.toInt()
                recorder.setBattery(t.batteryPercent.toInt())
            }
        }

        override fun onControlMessage(message: String) {
            deviceInfo.value = ble.deviceInfo
        }

        override fun onCapabilities(caps: Capabilities) {
            this@MuseHub.caps.value = caps
        }

        override fun onError(what: String) {
            Log.w(TAG, "ble: $what")
            errors.value = what
            pushLog(what, LogKind.ERROR)
        }

        override fun onRssi(value: Int) {
            rssi.value = value
        }

        override fun onLog(line: String, kind: LogKind) {
            pushLog(line, kind)
        }
    }
}
