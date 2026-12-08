package com.neuroskill.muserecorder.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.neuroskill.muserecorder.R
import com.neuroskill.muserecorder.ble.MuseProtocol.RlsCorrector
import com.neuroskill.muserecorder.ble.MuseProtocol.SampleBatch
import com.neuroskill.muserecorder.util.Locales
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class Protocol { ATHENA, LEGACY }

enum class ConnStatus { IDLE, SCANNING, CONNECTING, CONNECTED, STREAMING, RECONNECTING, DISCONNECTED }

data class ConnState(
    val status: ConnStatus = ConnStatus.IDLE,
    val name: String? = null,
    val address: String? = null,
    val protocol: Protocol? = null,
    val attempt: Int = 0,
    val message: String? = null,
    /** 正在积极寻找/等待头环：此期间需要保持手机不休眠，否则重连会被睡眠拖住 */
    val searching: Boolean = false,
)

data class ScanItem(val name: String?, val address: String, val rssi: Int, val lastSeenMs: Long)

data class DeviceInfo(
    val name: String? = null,
    val serial: String? = null,
    val firmware: String? = null,
    val hardware: String? = null,
    val preset: String? = null,
)

/** 设备能力（连接后探测） */
data class Capabilities(
    val eeg: Boolean = false,
    val accel: Boolean = false,
    val gyro: Boolean = false,
    val ppg: Boolean = false,     // legacy 3 通道 PPG
    val optics: Boolean = false,  // Athena 16 通道光学
    val telemetry: Boolean = false,
)

/** 日志类别（连接日志按色区分） */
enum class LogKind { INFO, OK, WARN, ERROR }

/**
 * Muse BLE 客户端：扫描、连接、GATT 串行配置、双协议解码、
 * 数据看门狗与自动重连。
 *
 * 所有 onXxx 回调在 Binder 线程触发，实现方需自行保证线程安全。
 *
 * 连接部分的结构（v1.9.0 重写）：
 *  - 每次连接尝试是一个独立的 [Attempt]，自带回调与等待对象；回调只认自己这一次，
 *    旧尝试的残留回调一律丢弃，不会把新一轮连接搅失败。
 *  - [runConnectionLoop] 是唯一的重连循环；用户断开或发起新连接时用「代数」让旧循环失效，
 *    任何时候最多只有一个循环在跑。
 *  - 断线后先探测头环是否还在线（[probeAdvertising]），再按 [ReconnectPolicy] 的节奏重连。
 */
@SuppressLint("MissingPermission")
class MuseBle(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onState(state: ConnState)
        fun onEeg(batch: SampleBatch, auxIncluded: Boolean)
        fun onAcc(batch: SampleBatch)
        fun onGyro(batch: SampleBatch)
        fun onPpg(batch: SampleBatch)
        fun onOptics(batch: SampleBatch)
        fun onBattery(percent: Int)
        fun onTelemetry(t: MuseProtocol.Telemetry)
        fun onControlMessage(message: String)
        fun onCapabilities(caps: Capabilities)
        fun onError(what: String)
        fun onRssi(rssi: Int)
        fun onLog(line: String, kind: LogKind = LogKind.INFO)
    }

    companion object {
        private const val TAG = "MuseBle"
        private const val WATCHDOG_STALL_MS = 5000L
        private const val WATCHDOG_DROP_MS = 12000L

        /** 看门狗主动断开后等系统回报的上限；超过就按「已断开」处理（蓝牙服务异常时可能永远不回报） */
        private const val DROP_CONFIRM_MS = 3000L

        /** 蓝牙链路连上后，等读出设备信息的上限 */
        private const val SERVICES_WAIT_MS = 12000L

        /** 同一应用两次启动扫描的最短间隔（安卓限制 30 秒内最多 5 次，超限直接报错） */
        private const val MIN_SCAN_INTERVAL_MS = 6500L

        /** 断开前信号强于此值就不太像距离问题 */
        private const val RSSI_STRONG_DBM = -70

        // 内部结果码（系统状态码之外的几种情况）
        private const val R_LINK_LOST = Int.MIN_VALUE + 11
        private const val R_ABORTED = Int.MIN_VALUE + 12
        private const val R_DISCOVER_START = Int.MIN_VALUE + 13

        private const val EEG_COMPLETE_IDX_LEGACY = 1   // AF7 包到达即一组完成
        private const val PPG_COMPLETE_IDX_LEGACY = 2   // red 包到达即一组完成
        val ATHENA_PRESETS = setOf(
            "p20", "p21", "p50", "p51", "p60", "p61",
            "p1034", "p1035", "p1041", "p1042", "p1043", "p1044", "p1045", "p1046", "p4129",
        )
    }

    // ---------------- 配置（连接前由外部设置） ----------------

    @Volatile var wantAccel = true
    @Volatile var wantGyro = true
    @Volatile var wantPpg = true
    @Volatile var preset: String? = null        // null = 自动（Athena p1041 / legacy p21）
    @Volatile var lowLatency = true
    @Volatile var lightOff = false
    @Volatile var autoReconnect = true

    /** 正在录制（影响静候阶段的重连节奏） */
    @Volatile var recording = false

    /** 「保持连接」的意愿变化时通知；用于落盘，App 被系统结束后重启可据此恢复 */
    @Volatile var onWantChanged: ((Boolean) -> Unit)? = null

    /** 头环的蓝牙地址变了（旧地址, 新地址）；外部据此更新保存的设备 */
    @Volatile var onAddressChanged: ((String, String) -> Unit)? = null

    @Volatile var currentState = ConnState()
        private set

    val scanResults = LinkedHashMap<String, ScanItem>()
    var deviceInfo = DeviceInfo()
        private set

    // ---------------- 内部状态 ----------------

    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private var scanJob: Job? = null
    private var scanCallback: ScanCallback? = null
    @Volatile private var deepScan = false

    /** 最近一次启动扫描的时刻（elapsedRealtime）；用户扫描与重连探测共用这个限额 */
    @Volatile private var lastScanStartMs = 0L

    private var scope: CoroutineScope? = null

    /** 当前这一次连接尝试；只在尝试进行期间非空 */
    @Volatile private var session: Attempt? = null
    private var targetName: String? = null
    private var targetAddress: String? = null
    @Volatile private var shouldStayConnected = false

    /** 连接代数：每次用户发起新连接或断开都 +1，旧的重连循环据此知道自己已失效 */
    private val generation = AtomicInteger(0)

    /** 用来立刻唤醒重连循环里的等待（用户断开、手机蓝牙恢复时不必等到超时） */
    @Volatile private var loopWake: CompletableDeferred<Unit>? = null

    @Volatile private var lastDataMs = 0L
    private var caps = Capabilities()

    /** 本次连接里最近读到的头环电量，断线时写进日志帮助判断原因 */
    @Volatile private var lastBattery = -1

    /** 重连循环自己决定不再继续时（例如连上的不是 Muse），留在状态里的最后一句提示 */
    @Volatile private var giveUpMessage: String? = null

    private val controlAssembler = MuseProtocol.ControlAssembler()

    private var eegCorrector: RlsCorrector? = null
    private var accCorrector: RlsCorrector? = null
    private var gyroCorrector: RlsCorrector? = null
    private var ppgCorrector: RlsCorrector? = null
    private var opticsCorrector: RlsCorrector? = null

    private val legacyEeg = Array(5) { FloatArray(MuseProtocol.LEGACY_EEG_SAMPLES) }
    private val legacyEegArrival = DoubleArray(5) { Double.MAX_VALUE }
    private var legacyEegLastTm = -1
    private var legacyEegSampleIndex = 0L

    private val legacyPpg = Array(3) { FloatArray(MuseProtocol.LEGACY_PPG_SAMPLES) }
    private var legacyPpgLastTm = -1
    private var legacyPpgSampleIndex = 0L

    @Volatile private var lastCmdMs = 0L

    /** 本轮连接尝试被中止（用户断开 / 被新连接取代 / 手机蓝牙关闭）：不算失败，不写日志 */
    private class Stopped : CancellationException("connection attempt stopped")

    /** 等了足够久蓝牙链路都没建立起来。静候阶段等不到头环属于正常现象，这类失败不刷屏 */
    private class LinkTimeout(message: String) : IllegalStateException(message)

    /**
     * 一次连接尝试的独立上下文。每次尝试新建一个，回调只认自己这个实例——
     * 旧尝试残留的回调（例如延迟发起的设备信息读取）不会再搅到新一轮连接上。
     */
    private class Attempt(val device: BluetoothDevice, val gen: Int, val retry: Int, val auto: Boolean) {
        lateinit var gatt: BluetoothGatt

        /** 蓝牙链路连上。链路断开或本次尝试被中止时也会被唤醒，由调用方判断是哪种情况 */
        val connected = CompletableDeferred<Unit>()

        /** 链路断开（任何原因）或本次尝试被中止 */
        val lost = CompletableDeferred<Unit>()

        /** 读设备信息的结果（服务发现） */
        val services = CompletableDeferred<Int>()
        @Volatile var mtu: CompletableDeferred<Int>? = null
        @Volatile var descriptor: CompletableDeferred<Int>? = null

        @Volatile var everConnected = false
        @Volatile var streaming = false
        @Volatile var dataOn = false             // 正式开流之后才采用数据（见 startStream）
        @Volatile var selfClosed = false        // 由看门狗主动断开
        @Volatile var aborted = false           // 被中止（非失败）
        @Volatile var closed = false
        @Volatile var endStatus = 0
        val handled = AtomicBoolean(false)      // 断开处理只执行一次
        var control: BluetoothGattCharacteristic? = null
        var protocol: Protocol? = null
        var streamingAtMs = 0L
        var lostAtMs = 0L
        /** 数据流期间最后一个数据包的时刻（断开时记下，用来算真正中断了多久；0 = 没进过数据流） */
        var dataUntilMs = 0L
        @Volatile var lastRssi = Int.MIN_VALUE

        init {
            lost.invokeOnCompletion { connected.complete(Unit) }
        }

        /** 唤醒所有等待方并带上结果码 */
        fun wake(result: Int) {
            services.complete(result)
            mtu?.complete(result)
            descriptor?.complete(result)
        }

        /**
         * 关闭并释放这次连接的句柄。可以重复调用。
         * 「已结束」标记可能先于句柄到手就被置上（发起连接期间被中止），所以只要句柄在就关。
         */
        fun close() {
            closed = true
            if (this::gatt.isInitialized) {
                try { gatt.disconnect() } catch (_: Exception) {}
                try { gatt.close() } catch (_: Exception) {}
            }
        }
    }

    /** 探测头环是否还在线（还在广播）的结果 */
    private class Probe(
        val tried: Boolean,
        val seen: Boolean,
        val rssi: Int = 0,
        val address: String? = null,
        val error: Int = 0,
    ) {
        companion object {
            /** 没有探测（首次连接由用户刚扫描到，不必探测） */
            val NONE = Probe(tried = false, seen = false)
        }
    }

    // ====================== 扫描 ======================

    private fun has(p: String) =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    /** 按当前应用语言取字符串 */
    private fun str(id: Int, vararg args: Any): String =
        Locales.ctx(context).getString(id, *args)

    fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) has(Manifest.permission.BLUETOOTH_SCAN)
        else has(Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 || has(Manifest.permission.BLUETOOTH_CONNECT)

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    /** 开始扫描；返回 false 表示无权限或蓝牙未开启 */
    fun startScan(scope: CoroutineScope, deep: Boolean): Boolean {
        val a = adapter ?: return false
        if (!a.isEnabled || !hasScanPermission()) return false
        stopScanInternal()
        deepScan = deep
        synchronized(scanResults) { scanResults.clear() }
        setState(currentState.copy(status = ConnStatus.SCANNING, message = null, searching = false))
        val scanner = a.bluetoothLeScanner ?: return false
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        val filters = if (deep) null
        else listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(MuseUuids.ADVERTISED_SERVICE)).build())
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device.name
                if (deep && (name == null || !name.startsWith("Muse"))) return
                val item = ScanItem(name, result.device.address, result.rssi, System.currentTimeMillis())
                synchronized(scanResults) { scanResults[item.address] = item }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "scan failed: $errorCode")
                setState(currentState.copy(status = ConnStatus.IDLE, message = str(R.string.err_scan_fmt, errorCode)))
            }
        }
        scanCallback = cb
        lastScanStartMs = SystemClock.elapsedRealtime()
        try {
            scanner.startScan(filters, settings, cb)
        } catch (e: SecurityException) {
            Log.e(TAG, "startScan", e)
            return false
        }
        scanJob = scope.launch {
            delay(if (deep) 12000L else 10000L)
            stopScanInternal()
            setState(currentState.copy(status = ConnStatus.IDLE))
        }
        return true
    }

    fun stopScan() {
        stopScanInternal()
        if (currentState.status == ConnStatus.SCANNING)
            setState(currentState.copy(status = ConnStatus.IDLE))
    }

    private fun stopScanInternal() {
        scanJob?.cancel(); scanJob = null
        val cb = scanCallback
        scanCallback = null
        if (cb != null) {
            try { adapter?.bluetoothLeScanner?.stopScan(cb) } catch (_: Exception) {}
        }
    }

    // ====================== 连接：对外 ======================

    /** 用户是否希望保持连接（断线后一直自动重连，直到用户主动断开） */
    val wantsConnection: Boolean get() = shouldStayConnected

    /**
     * @param justScanned 这个地址是用户刚刚扫描到的：直接连，不必先确认头环在线。
     *   false = 用的是上次保存的设备（重开 App 后恢复连接、点「上次设备」）：
     *   头环可能重启过、换了地址，先花一两秒确认它在线并跟上新地址
     */
    fun connect(scope: CoroutineScope, address: String, name: String?, justScanned: Boolean = true) {
        val a = adapter
        if (a == null || !hasConnectPermission()) {
            setState(ConnState(ConnStatus.DISCONNECTED, message = str(R.string.err_no_permission)))
            return
        }
        // 同一头环已在连接/重连途中：不重复发起（否则会有两个循环互相关对方的连接）
        val cur = session
        if (cur != null && shouldStayConnected && cur.device.address.equals(address, ignoreCase = true)) return
        stopScanInternal()
        this.scope = scope
        targetAddress = address
        targetName = name
        val device = try {
            a.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            setState(ConnState(ConnStatus.DISCONNECTED, message = str(R.string.err_invalid_addr)))
            return
        }
        supersede()
        setWant(true)
        val gen = generation.get()
        // 先同步把状态置为「连接中」再启动循环：前台服务一启动就会看状态，看到空闲会立刻自行退出
        setStateIf(gen, ConnState(ConnStatus.CONNECTING, targetName, device.address, searching = true))
        scope.launch { runConnectionLoop(gen, device, justScanned) }
    }

    /** 用户主动断开 */
    fun disconnect() {
        setWant(false)
        supersede()
        stopScanInternal()
        setState(ConnState(ConnStatus.DISCONNECTED, name = targetName, address = targetAddress))
    }

    /** 外部原因要求彻底断开（带提示语） */
    fun forceReset(reason: String) {
        setWant(false)
        supersede()
        stopScanInternal()
        setState(ConnState(ConnStatus.DISCONNECTED, name = targetName, address = targetAddress, message = reason))
    }

    /** 手机蓝牙被关闭：不放弃，关掉手里这次连接；重连循环会在蓝牙恢复后自动继续 */
    fun onBluetoothOff() {
        if (!shouldStayConnected) {
            forceReset(str(R.string.bluetooth_off_short))
            return
        }
        endCurrent()
        wakeLoop()
    }

    /** 手机蓝牙恢复：立刻唤醒重连循环 */
    fun onBluetoothOn() = wakeLoop()

    private fun setWant(v: Boolean) {
        if (shouldStayConnected == v) return
        shouldStayConnected = v
        onWantChanged?.invoke(v)
    }

    private fun alive(gen: Int) = shouldStayConnected && generation.get() == gen

    /** 开新一代连接：让上一轮重连循环立即失效，并关掉它手里的连接 */
    private fun supersede() {
        generation.incrementAndGet()
        endCurrent()
        wakeLoop()
    }

    private fun endCurrent() {
        val at = session ?: return
        endAttempt(at)
    }

    /** 中止这次尝试（用户断开、被新连接取代或手机蓝牙关闭）：不记为失败 */
    private fun endAttempt(at: Attempt) {
        at.aborted = true
        at.streaming = false
        if (session === at) session = null
        at.wake(R_ABORTED)
        at.close()
        at.lost.complete(Unit)
    }

    /** 只在「这一代」仍然当家时才更新状态，避免覆盖用户随后发起的新连接 */
    private fun setStateIf(gen: Int, s: ConnState) {
        if (generation.get() == gen) setState(s)
    }

    private fun setState(s: ConnState) {
        currentState = s
        // 界面层出任何问题都不许打断重连循环：状态照常更新，异常只记下来
        // （旧版就是因为写状态日志时抛了异常，循环一进入「重连中」就死了）
        try {
            listener.onState(s)
        } catch (e: Exception) {
            Log.e(TAG, "onState listener failed", e)
        }
    }

    private suspend fun nap(ms: Long) {
        val w = loopWake?.takeIf { !it.isCompleted }
            ?: CompletableDeferred<Unit>().also { loopWake = it }
        withTimeoutOrNull(ms) { w.await() }
    }

    private fun wakeLoop() {
        loopWake?.complete(Unit)
    }

    private fun deviceLabel(device: BluetoothDevice): String =
        targetName?.takeIf { it.isNotBlank() } ?: device.address

    // ====================== 连接：重连主循环 ======================

    /**
     * 首次连接 → 数据流 → 断线后按节奏重连，直到用户断开或关闭了自动重连。
     * 同一时刻只会跑一个循环（见 [generation]）。
     */
    private suspend fun runConnectionLoop(gen: Int, initialDevice: BluetoothDevice, justScanned: Boolean) {
        var device = initialDevice
        var retry = 0                                   // 0 = 首次连接；≥1 = 断线后的第 N 次重连
        var searchSinceMs = System.currentTimeMillis()  // 本轮搜索的起点（积极搜索 / 静候按它划分）
        var dropAtMs = 0L                               // 上一次数据流中断的时刻
        giveUpMessage = null                            // 循环自己决定不再重连时，给用户看的最后一句
        var stuck = 0                                   // 连续「头环在线却连不上」的次数
        var lastSeen: Boolean? = null                   // 上一次探测是否看到头环
        var lastScanError = 0
        var hintedOff = false
        var hintedStuck = false
        var waitedWholeCycle = false                   // 静候阶段这次尝试已经等满了一个周期（见下）

        while (alive(gen)) {
            if (adapter == null) {
                setWant(false)
                giveUpMessage = str(R.string.err_no_permission)
                break
            }

            // 手机蓝牙被关闭：原地等到重新打开（旧版会就此彻底放弃）
            if (!isBluetoothEnabled()) {
                setStateIf(
                    gen,
                    ConnState(
                        ConnStatus.RECONNECTING, targetName, device.address,
                        attempt = maxOf(retry, 1), message = str(R.string.msg_bt_off),
                    ),
                )
                listener.onLog(str(R.string.log_bt_off), LogKind.WARN)
                while (alive(gen) && !isBluetoothEnabled()) nap(1000L)
                if (!alive(gen)) break
                listener.onLog(str(R.string.log_bt_restored), LogKind.OK)
            }

            val passive = ReconnectPolicy.isPassive(System.currentTimeMillis() - searchSinceMs)

            // 每次重连都先花一两秒看头环是否还在广播（头环在线时几乎立刻能扫到，只慢零点几秒）：
            // 日志里能马上回答「头环是不是关机了」，也能跟上换了蓝牙地址的头环。
            // 首次连接且地址是用户刚扫描到的，不必探测
            val probe = if (retry >= 1 || !justScanned) probeAdvertising(device.address, targetName) else Probe.NONE
            if (probe.address != null && !probe.address.equals(device.address, ignoreCase = true)) {
                // 头环换了蓝牙地址（部分旧款用随机地址）：跟着换
                val moved = try { adapter?.getRemoteDevice(probe.address) } catch (_: IllegalArgumentException) { null }
                if (moved != null) {
                    val oldAddress = device.address
                    listener.onLog(str(R.string.log_address_changed_fmt, oldAddress, probe.address), LogKind.WARN)
                    device = moved
                    targetAddress = probe.address
                    onAddressChanged?.invoke(oldAddress, probe.address)
                }
            }
            if (probe.error != lastScanError) {
                if (probe.error > 0) listener.onLog(str(R.string.log_probe_error_fmt, probe.error), LogKind.WARN)
                lastScanError = probe.error
            }
            if (probe.tried && probe.seen != lastSeen) {
                listener.onLog(
                    if (probe.seen) str(R.string.log_probe_seen_fmt, probe.rssi)
                    else str(R.string.log_probe_missing_fmt, (ReconnectPolicy.PROBE_MS / 1000).toInt()),
                    if (probe.seen) LogKind.OK else LogKind.ERROR,
                )
                lastSeen = probe.seen
            }

            // 探测期间蓝牙刚好被关掉：不发起这次连接，回到顶部等蓝牙恢复
            if (!isBluetoothEnabled()) continue

            setStateIf(
                gen,
                if (retry == 0) {
                    ConnState(ConnStatus.CONNECTING, targetName, device.address, searching = true)
                } else {
                    ConnState(
                        ConnStatus.RECONNECTING, targetName, device.address, attempt = retry,
                        searching = !passive,
                        message = when {
                            !probe.tried -> str(R.string.msg_reconnecting)
                            probe.seen -> str(R.string.msg_headband_nearby)
                            passive -> str(R.string.msg_passive)
                            else -> str(R.string.msg_headband_missing)
                        },
                    )
                },
            )

            // 静候阶段且没看到头环：这次尝试挂系统后台连接（头环一出现系统会自动连上）
            val auto = passive && !probe.seen
            try {
                dropAtMs = connectOnce(device, gen, retry, probe, passive, dropAtMs)
                // 走到这里 = 数据流恢复过、之后又断了：新一轮重连从第 1 次重新开始
                retry = 1
                searchSinceMs = dropAtMs
                stuck = 0
                lastSeen = null
                hintedOff = false
                hintedStuck = false
            } catch (e: Stopped) {
                if (!alive(gen)) break
                continue        // 例如手机蓝牙被关闭：回到循环顶部等待恢复
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "connect attempt #$retry failed", e)
                retry++
                stuck = if (probe.seen) stuck + 1 else 0
                // 静候阶段「没等到头环」是正常现象，不刷屏；头环在线却连不上、
                // 或连上后出问题，照常记下来
                val quiet = passive && !probe.seen && e is LinkTimeout
                // 静候阶段挂着系统后台连接等满了一个周期：两次探测之间的等待已经等过了
                waitedWholeCycle = quiet && auto
                if (!quiet) listener.onLog(str(R.string.log_failed_fmt, e.message ?: e.javaClass.simpleName), LogKind.ERROR)
            }
            if (!alive(gen)) break
            if (!autoReconnect) break

            // ---- 这一步失败：等一会儿再来 ----
            val since = System.currentTimeMillis() - searchSinceMs
            val passiveNext = ReconnectPolicy.isPassive(since)
            val waitMs = if (passiveNext) {
                if (waitedWholeCycle) 0L else ReconnectPolicy.rearmMs(recording)
            } else {
                ReconnectPolicy.backoffMs(retry)
            }
            waitedWholeCycle = false
            val seen = lastSeen == true
            setStateIf(
                gen,
                ConnState(
                    ConnStatus.RECONNECTING, targetName, device.address, attempt = retry,
                    message = when {
                        seen && stuck >= ReconnectPolicy.STUCK_AFTER -> str(R.string.log_bt_stuck)
                        seen -> str(R.string.msg_headband_nearby)
                        passiveNext -> str(R.string.log_headband_off_hint)
                        else -> str(R.string.log_backoff_fmt, ((waitMs + 999) / 1000).toInt())
                    },
                    searching = !passiveNext,
                ),
            )
            if (seen && stuck >= ReconnectPolicy.STUCK_AFTER && !hintedStuck) {
                hintedStuck = true
                listener.onError(str(R.string.log_bt_stuck))
            }
            if (!seen && passiveNext && !hintedOff) {
                hintedOff = true
                listener.onError(str(R.string.log_headband_off_hint))
            }
            nap(waitMs)
        }

        // 循环结束：只有「这一代」仍在当家时才收尾（用户断开时它自己已经改过状态）
        if (generation.get() == gen) {
            val msg: String? = if (shouldStayConnected) {
                setWant(false)
                str(R.string.log_reconnect_stopped).also { listener.onLog(it, LogKind.WARN) }
            } else {
                giveUpMessage
            }
            setState(ConnState(ConnStatus.DISCONNECTED, name = targetName, address = targetAddress, message = msg))
        }
    }

    // ====================== 连接：单次尝试 ======================

    /**
     * 单次完整连接周期：连上 → 读设备信息 → 订阅 → 开流 → 挂起直到断开。
     * 正常返回 = 数据流曾经正常、之后断开，返回断开时刻；失败抛异常；被中止抛 [Stopped]。
     */
    private suspend fun connectOnce(
        device: BluetoothDevice,
        gen: Int,
        retry: Int,
        probe: Probe,
        passive: Boolean,
        prevDropMs: Long,
    ): Long {
        // 静候阶段且没看到头环：挂系统后台连接（头环一出现系统会自动连上）；其余情况直连
        val auto = passive && !probe.seen
        val at = Attempt(device, gen, retry, auto)
        // 先登记再发起：系统偶尔会在「发起连接」这一步还没返回时就回报「已断开」，
        // 登记晚了这次回调会被当成残留丢掉，只能白等到超时，还把真实原因记成「超时」
        session = at
        val g = try {
            device.connectGatt(context, auto, callbackFor(at), BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            Log.w(TAG, "connectGatt failed", e)
            null
        }
        if (g == null) {
            if (session === at) session = null
            throw IllegalStateException(str(R.string.err_connect_gatt))
        }
        at.gatt = g
        lastDataMs = System.currentTimeMillis()
        lastBattery = -1
        controlAssembler.reset()
        caps = Capabilities()
        // 序号与「重连中（第 N 次）」「重连成功（第 N 次重连）」用同一个数，免得同一次尝试前后对不上
        listener.onLog(
            if (auto) str(R.string.log_connect_bg_fmt, deviceLabel(device), maxOf(retry, 1))
            else str(R.string.log_connect_fmt, deviceLabel(device), maxOf(retry, 1)),
            LogKind.INFO,
        )
        // 关键：connectGatt 之后不要立刻读设备信息——必须等系统回报「已连上」再延迟 300ms
        // （见 callbackFor / discoverLater），否则多数手机直接报 133 失败
        try {
            // ① 等蓝牙链路建立。探测过且没看到头环时早点收，去探下一轮；
            //    看到过头环、或没探测过（首次连接）则多等一会儿
            val waitMs = when {
                // 静候阶段没看到头环：系统后台连接要挂满一个周期（把这次尝试和之后两次探测之间的
                // 等待合成一段），这样头环一开机就能被系统直接连上。连接是系统代为完成的，
                // 不需要 App 醒着——手机锁屏休眠时也连得回来
                auto -> ReconnectPolicy.rearmMs(recording) * 2
                else -> ReconnectPolicy.connectWaitMs(seen = probe.seen || !probe.tried)
            }
            withTimeoutOrNull(waitMs) { at.connected.await() }
            ensureLive(at)                                  // 已断开 / 被中止 → 抛出
            if (!at.everConnected) throw LinkTimeout(str(R.string.err_conn_timeout))

            // ② 读设备信息（由回调一侧延迟发起）
            val svc = withTimeoutOrNull(SERVICES_WAIT_MS) { at.services.await() }
            ensureLive(at)
            when {
                // 等待期间链路断了 / 被中止：说清楚是哪种，不要把内部结果码当「系统蓝牙错误」报出来
                svc == R_LINK_LOST -> throw IllegalStateException(failureText(at))
                svc == R_ABORTED -> throw Stopped()
                svc == null -> throw IllegalStateException(str(R.string.err_services_timeout))
                svc == R_DISCOVER_START -> throw IllegalStateException(str(R.string.err_discover_start))
                svc != BluetoothGatt.GATT_SUCCESS ->
                    throw IllegalStateException(str(R.string.err_services_fmt, describeGattStatus(svc)))
            }
            listener.onLog(str(R.string.log_services_done), LogKind.OK)

            // ③ Athena 数据帧较长，协商更大的传输单位（尽力而为）
            requestMtuSafe(at)
            ensureLive(at)

            // ④ 判断协议
            val charMap = HashMap<UUID, BluetoothGattCharacteristic>()
            try {
                for (s in g.services) for (c in s.characteristics) charMap[c.uuid] = c
            } catch (_: Exception) {
            }
            val proto = when {
                charMap.containsKey(MuseUuids.ATHENA_DATA1) -> Protocol.ATHENA
                charMap.containsKey(MuseUuids.EEG_TP9) -> Protocol.LEGACY
                // 首次连接读到空清单 = 不是 Muse；重连时读到空清单多半是一时的问题，
                // 旧版会就此彻底断开，现在按失败重试
                retry == 0 -> {
                    setWant(false)
                    giveUpMessage = str(R.string.err_not_muse)
                    throw Stopped()
                }
                else -> throw IllegalStateException(str(R.string.err_not_muse))
            }
            at.protocol = proto
            at.control = charMap[MuseUuids.CONTROL] ?: throw IllegalStateException(str(R.string.err_no_control))
            setStateIf(gen, ConnState(ConnStatus.CONNECTED, targetName, device.address, protocol = proto, searching = true))

            // ⑤ 订阅数据
            var subscribed = 0
            when (proto) {
                Protocol.ATHENA -> {
                    caps = Capabilities(eeg = true, optics = true, accel = true, gyro = true)
                    if (subscribe(at, charMap[MuseUuids.CONTROL]!!)) subscribed++
                    if (subscribe(at, charMap[MuseUuids.ATHENA_DATA1]!!)) subscribed++
                    charMap[MuseUuids.ATHENA_DATA2]?.let { if (subscribe(at, it)) subscribed++ }
                }
                Protocol.LEGACY -> {
                    val eegChars = MuseUuids.LEGACY_EEG_CHANNELS.mapNotNull { charMap[it] }
                    if (eegChars.size < 5) throw IllegalStateException(str(R.string.err_eeg_chars_fmt, eegChars.size))
                    caps = Capabilities(
                        eeg = true,
                        accel = charMap.containsKey(MuseUuids.ACCELEROMETER),
                        gyro = charMap.containsKey(MuseUuids.GYRO),
                        ppg = charMap.containsKey(MuseUuids.PPG1),
                        telemetry = charMap.containsKey(MuseUuids.TELEMETRY),
                    )
                    charMap[MuseUuids.TELEMETRY]?.let { if (subscribe(at, it)) subscribed++ }
                    if (caps.accel && wantAccel) charMap[MuseUuids.ACCELEROMETER]?.let { if (subscribe(at, it)) subscribed++ }
                    if (caps.gyro && wantGyro) charMap[MuseUuids.GYRO]?.let { if (subscribe(at, it)) subscribed++ }
                    if (caps.ppg && wantPpg) {
                        if (subscribe(at, charMap[MuseUuids.PPG1]!!)) subscribed++
                        if (subscribe(at, charMap[MuseUuids.PPG2]!!)) subscribed++
                        if (subscribe(at, charMap[MuseUuids.PPG3]!!)) subscribed++
                    }
                    for (c in eegChars) if (subscribe(at, c)) subscribed++
                    if (subscribe(at, charMap[MuseUuids.CONTROL]!!)) subscribed++
                }
            }
            if (subscribed == 0) throw IllegalStateException(str(R.string.err_no_subscribe))
            listener.onCapabilities(caps)
            ensureLive(at)

            // ⑥ 初始化与开流
            resetStreamState()
            when (proto) {
                Protocol.ATHENA -> {
                    if (lightOff) { sendCommand(at, "L0"); delay(150) }
                    sendCommand(at, "v6"); delay(200)
                    sendCommand(at, "s"); delay(200)
                    sendCommand(at, "h"); delay(200)
                    sendCommand(at, normalizedPreset(proto)); delay(200)
                    sendCommand(at, "dc001"); delay(60)
                    sendCommand(at, "dc001"); delay(100)
                    if (lowLatency) { sendCommand(at, "L1"); delay(100) }
                    startStream(at) { sendCommand(at, "s") }
                    delay(250)
                }
                Protocol.LEGACY -> {
                    sendCommand(at, normalizedPreset(proto)); delay(250)
                    sendCommand(at, "v1"); delay(200)
                    sendCommand(at, "s"); delay(200)   // 状态查询（回复含电量 bp）
                    startStream(at) { sendCommand(at, "d") }   // 开始数据流
                    delay(200)
                }
            }
            ensureLive(at)

            at.streaming = true
            at.streamingAtMs = System.currentTimeMillis()
            lastDataMs = at.streamingAtMs
            setStateIf(gen, ConnState(ConnStatus.STREAMING, targetName, device.address, protocol = proto))
            if (retry > 0 && prevDropMs > 0) {
                listener.onLog(
                    str(R.string.log_reconnected_fmt, retry, ((at.streamingAtMs - prevDropMs) / 1000).toInt()),
                    LogKind.OK,
                )
            }

            // ⑦ 数据流期间：看门狗盯着，直到断开
            val watchJob = scope?.launch { watchdog(at) }
            try {
                at.lost.await()
            } finally {
                watchJob?.cancel()
            }
            if (!alive(gen)) throw Stopped()
            // 「中断了多久」从最后一个数据包算起，而不是从 App 发现断线算起：
            // 链路还在但头环已经不发包时，看门狗要十几秒后才发现，这段时间同样是中断。
            // 被中止（例如手机蓝牙被关闭）时没有记录时刻，就以现在为准——
            // 否则新一轮重连会把 0 当成起点，误以为早已过了积极搜索的阶段
            val since = if (at.dataUntilMs > 0L) at.dataUntilMs else at.lostAtMs
            return if (since > 0L) since else System.currentTimeMillis()
        } finally {
            if (session === at) endAttempt(at) else at.close()
        }
    }

    /**
     * 正式开流。配置过程中头环可能已经吐过一小段数据（中间的「开始 / 暂停」命令），
     * 那一段不采用：从这一刻起收到的数据才算数，时间戳也从这里重新起算——
     * 否则开头这一小段会被当成「数据停了一秒」，之后两三秒的时间戳都被拉歪，还会出现倒退
     */
    private fun startStream(at: Attempt, send: () -> Unit) {
        resetStreamState()
        at.dataOn = true
        send()
    }

    /** 每个等待点之后调用：被中止 → [Stopped]；链路已断 → 记为一次失败 */
    private fun ensureLive(at: Attempt) {
        if (!alive(at.gen)) throw Stopped()
        if (at.lost.isCompleted) {
            if (at.aborted) throw Stopped()
            throw IllegalStateException(failureText(at))
        }
    }

    /** 连接阶段的失败原因：区分「没连上」与「连上后马上又断开」 */
    private fun failureText(at: Attempt): String =
        if (at.everConnected) str(R.string.link_up_then_down_fmt, causeText(at, at.endStatus))
        else causeText(at, at.endStatus)

    /**
     * 断开原因的大白话。状态码 0 的本义是「本 App 调用了断开、系统正常回报」；
     * 但 App 没发起断开时系统也可能回 0（对端正常关闭，或刚连上就被拆掉），
     * 这时不能记成「App 断的」或「手机断的」，如实写成系统没给原因
     */
    private fun causeText(at: Attempt, status: Int): String =
        if (status == 0 && !at.selfClosed) str(R.string.gatt_no_reason) else describeGattStatus(status)

    /** 链路已断开（系统回调上报，或看门狗兜底）：记原因、唤醒等待方、释放连接。重复调用无副作用 */
    private fun linkLost(at: Attempt, status: Int) {
        if (!at.handled.compareAndSet(false, true)) return
        at.endStatus = status
        at.lostAtMs = System.currentTimeMillis()
        at.dataUntilMs = if (at.streaming) maxOf(lastDataMs, at.streamingAtMs) else 0L
        val wasStreaming = at.streaming
        at.streaming = false
        if (session === at) session = null
        if (wasStreaming) logDrop(at, status)
        at.wake(R_LINK_LOST)
        at.close()
        at.lost.complete(Unit)
    }

    /** 把一次意外断线写进日志：谁断的、断了多久、断开前的信号与电量，再给一句推断 */
    private fun logDrop(at: Attempt, status: Int) {
        if (at.selfClosed) return         // 看门狗已经写过「数据中断」
        val why = causeText(at, status)
        val up = hms(System.currentTimeMillis() - at.streamingAtMs)
        val rssi = at.lastRssi
        val batt = lastBattery
        listener.onLog(
            if (rssi != Int.MIN_VALUE) {
                str(
                    R.string.log_link_lost_fmt, why, up, rssi,
                    if (batt >= 0) "$batt%" else str(R.string.unknown),
                )
            } else {
                str(R.string.log_link_lost_bare_fmt, why, up)
            },
            LogKind.ERROR,
        )
        when (LinkStatus.classify(status)) {
            LinkEnd.SIGNAL_LOST -> if (rssi != Int.MIN_VALUE) {
                listener.onLog(
                    if (rssi >= RSSI_STRONG_DBM) str(R.string.hint_drop_strong_fmt, rssi)
                    else str(R.string.hint_drop_weak_fmt, rssi),
                    LogKind.WARN,
                )
            }
            LinkEnd.HEADBAND -> listener.onLog(str(R.string.hint_drop_headband), LogKind.WARN)
            else -> {}
        }
    }

    private fun hms(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    /** 数据流期间的看门狗：定期读信号；停流先唤醒一次，长时间没数据就断开重连 */
    private suspend fun watchdog(at: Attempt) {
        var rssiTick = 0
        var nudgedForData = 0L      // 已经针对哪个「最后数据时刻」唤醒过，避免同一次停滞反复发命令
        while (true) {
            delay(2000L)
            if (session !== at || !at.streaming) break
            if (++rssiTick >= 2) {           // 每 4 秒读一次信号强度
                rssiTick = 0
                try { at.gatt.readRemoteRssi() } catch (_: Exception) {}
            }
            val idle = System.currentTimeMillis() - lastDataMs
            if (idle > WATCHDOG_DROP_MS) {
                listener.onError(str(R.string.log_no_data_fmt, (idle / 1000).toInt()))
                at.selfClosed = true
                try { at.gatt.disconnect() } catch (_: Exception) {}
                // 蓝牙服务异常时可能永远等不到「已断开」回调：兜底 3 秒后按已断开处理，
                // 否则会卡在「数据流正常」里再也不重连
                withTimeoutOrNull(DROP_CONFIRM_MS) { at.lost.await() }
                linkLost(at, LinkStatus.NO_CALLBACK)
                break
            } else if (idle > WATCHDOG_STALL_MS && nudgedForData != lastDataMs) {
                nudgedForData = lastDataMs
                listener.onLog(str(R.string.log_stall_fmt, (idle / 1000).toInt()), LogKind.WARN)
                // 数据已经断了这么久，这一段的样本是真的没了：时间戳从这里重新起算。
                // 数据恢复后 CSV 里留下一段真实的空档；不这样的话，之后所有样本的时间都会
                // 被整体挤前（看起来像没有断过），和同一行里按手机时间写的事件标记对不上
                resetStreamState()
                when (at.protocol) {
                    Protocol.ATHENA -> { sendCommand(at, "dc001"); delay(60); sendCommand(at, "s") }
                    Protocol.LEGACY -> sendCommand(at, "d")
                    null -> {}
                }
            }
        }
    }

    /** 连上后延迟 300ms 再读设备信息（立刻读在多数手机上会直接报 133）；
     *  从第 2 次重连起先清一次系统缓存——这是 133 死循环最常见的解法 */
    private suspend fun discoverLater(at: Attempt) {
        delay(300)
        if (session !== at) return
        if (at.retry >= 2) refreshGattCache(at.gatt)
        repeat(3) {
            if (session !== at || at.lost.isCompleted) return
            val ok = try { at.gatt.discoverServices() == true } catch (_: Exception) { false }
            if (ok) return
            delay(300)
        }
        at.services.complete(R_DISCOVER_START)
    }

    /** 系统蓝牙状态码 → 大白话（随应用语言；括号里保留原始码，报障时便于对照） */
    private fun describeGattStatus(s: Int): String = when (s) {
        0 -> str(R.string.gatt_ok)
        3 -> str(R.string.gatt_write_denied)
        5, 15, 143 -> str(R.string.gatt_insufficient_enc_fmt, s)
        8 -> str(R.string.gatt_timeout)
        19 -> str(R.string.gatt_remote_closed)
        22 -> str(R.string.gatt_local_closed)
        62 -> str(R.string.gatt_conn_fail)
        133 -> str(R.string.gatt_133)
        135 -> str(R.string.gatt_135)
        147 -> str(R.string.gatt_conn_timeout_fmt, s)
        257 -> str(R.string.gatt_257)
        LinkStatus.NO_CALLBACK -> str(R.string.link_lost_no_callback)
        else -> str(R.string.gatt_other_fmt, s)
    }

    /** 清除系统里缓存的设备信息（隐藏 API，失败忽略） */
    private fun refreshGattCache(g: BluetoothGatt) {
        try {
            val m = BluetoothGatt::class.java.getMethod("refresh")
            m.isAccessible = true
            m.invoke(g)
        } catch (_: Exception) {
        }
    }

    // ====================== 连接：探测头环是否在线 ======================

    /**
     * 断线后扫一小会儿，看头环是否还在广播。
     * 带过滤条件的扫描在锁屏时也允许；结果只在状态变化时写日志。
     */
    private suspend fun probeAdvertising(address: String, name: String?): Probe {
        val a = adapter ?: return Probe.NONE
        if (!a.isEnabled || !hasScanPermission()) return Probe.NONE
        val scanner = a.bluetoothLeScanner ?: return Probe.NONE
        awaitScanSlot()
        val done = CompletableDeferred<Probe>()
        val filters = listOf(
            ScanFilter.Builder().setDeviceAddress(address).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(MuseUuids.ADVERTISED_SERVICE)).build(),
        )
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val devAddress = try { result.device.address } catch (_: Exception) { return }
                val n = try { result.scanRecord?.deviceName } catch (_: Exception) { null }
                val hit = devAddress.equals(address, ignoreCase = true) ||
                    (name != null && n != null && n == name)
                if (hit) done.complete(Probe(tried = true, seen = true, result.rssi, devAddress, 0))
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (r in results) onScanResult(0, r)
            }

            override fun onScanFailed(errorCode: Int) {
                done.complete(Probe(tried = false, seen = false, error = errorCode))
            }
        }
        try {
            scanner.startScan(filters, settings, cb)
        } catch (e: Exception) {
            Log.w(TAG, "probe startScan", e)
            return Probe(tried = false, seen = false, error = -1)
        }
        val r = withTimeoutOrNull(ReconnectPolicy.PROBE_MS) { done.await() }
        try { scanner.stopScan(cb) } catch (_: Exception) {}
        return r ?: Probe(tried = true, seen = false)     // 扫满了没看到 = 不在线
    }

    /** 安卓限制 30 秒内最多启动 5 次扫描：离上次启动太近就等一等 */
    private suspend fun awaitScanSlot() {
        val since = SystemClock.elapsedRealtime() - lastScanStartMs
        if (since in 0 until MIN_SCAN_INTERVAL_MS) delay(MIN_SCAN_INTERVAL_MS - since)
        lastScanStartMs = SystemClock.elapsedRealtime()
    }

    // ====================== 配置步骤 ======================

    private suspend fun requestMtuSafe(at: Attempt) {
        if (at.closed) return
        val d = CompletableDeferred<Int>()
        at.mtu = d
        val ok = try { at.gatt.requestMtu(185) } catch (e: Exception) { false }
        if (!ok) { at.mtu = null; return }
        withTimeoutOrNull(3000L) { d.await() }
        at.mtu = null
    }

    /** 开启特征 notify（写 CCCD 并等待完成）；返回是否发起成功 */
    private suspend fun subscribe(at: Attempt, c: BluetoothGattCharacteristic): Boolean {
        if (at.closed) return false
        try { at.gatt.setCharacteristicNotification(c, true) } catch (_: Exception) {}
        val cccd = c.getDescriptor(MuseUuids.CCCD) ?: return false
        val d = CompletableDeferred<Int>()
        at.descriptor = d
        val initiated = try {
            if (Build.VERSION.SDK_INT >= 33) {
                at.gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                at.gatt.writeDescriptor(cccd)
            }
        } catch (e: Exception) {
            false
        }
        if (!initiated) { at.descriptor = null; return false }
        val st: Int? = withTimeoutOrNull(5000L) { d.await() }
        at.descriptor = null
        ensureLive(at)
        if (st == null) listener.onLog(str(R.string.log_sub_timeout_fmt, c.uuid.toString()), LogKind.WARN)
        else if (st != BluetoothGatt.GATT_SUCCESS) {
            listener.onLog(
                str(R.string.log_sub_fail_fmt, c.uuid.toString(), describeGattStatus(st)),
                LogKind.ERROR,
            )
        }
        return true
    }

    // ====================== 命令 ======================

    private fun normalizedPreset(proto: Protocol): String {
        val configured = preset?.trim()?.takeIf { it.isNotEmpty() }
        if (configured == null) return if (proto == Protocol.ATHENA) "p1041" else "p21"
        val p = if (configured.startsWith("p")) configured else "p$configured"
        if (proto == Protocol.ATHENA && p !in ATHENA_PRESETS) {
            listener.onError(str(R.string.warn_preset_fmt, p))
            return "p1041"
        }
        return p
    }

    /** 写控制命令；调用方需自行保证 ≥50ms 间隔（限速不阻塞超过 50ms） */
    private fun sendCommand(at: Attempt, cmd: String) {
        if (at.closed || at.lost.isCompleted) return
        val c = at.control ?: return
        val bytes = MuseProtocol.encodeCommand(cmd)
        val now = System.currentTimeMillis()
        val since = now - lastCmdMs
        if (since in 0 until 50) {
            try {
                Thread.sleep(50 - since)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        lastCmdMs = System.currentTimeMillis()
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val rc = at.gatt.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                if (rc != BluetoothStatusCodes.SUCCESS) {
                    listener.onLog(str(R.string.log_cmd_fail_fmt, cmd, rc), LogKind.ERROR)
                }
            } else {
                @Suppress("DEPRECATION")
                c.setValue(bytes)
                @Suppress("DEPRECATION")
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                at.gatt.writeCharacteristic(c)
            }
        } catch (_: Exception) {
        }
        Log.d(TAG, "cmd -> $cmd")
    }

    // ====================== GATT 回调 ======================

    /** 每次连接尝试一个独立的回调对象：只认自己这一次 */
    private fun callbackFor(at: Attempt) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt?, status: Int, newState: Int) {
            Log.i(TAG, "conn state: status=$status newState=$newState")
            if (session !== at) return          // 这一次已经被替换或关闭：残留回调直接丢弃
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (at.lost.isCompleted) return
                at.everConnected = true
                // 静候阶段是系统后台连接把链路连上的：这时 App 可能没有持有唤醒锁，接下来要读设备信息、
                // 开数据流，先标记「正在找/配头环」让前台服务把锁拿回来，免得手机又睡过去
                if (at.auto) setStateIf(at.gen, currentState.copy(searching = true))
                // 唤醒正在等「链路连上」的那一方——不唤醒它会白等到超时才往下走
                at.connected.complete(Unit)
                listener.onLog(str(R.string.log_gatt_connected), LogKind.OK)
                scope?.launch { discoverLater(at) }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                linkLost(at, status)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt?, status: Int) {
            at.services.complete(status)
        }

        override fun onMtuChanged(g: BluetoothGatt?, mtu: Int, status: Int) {
            at.mtu?.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else -1)
        }

        override fun onDescriptorWrite(g: BluetoothGatt?, descriptor: BluetoothGattDescriptor?, status: Int) {
            at.descriptor?.complete(status)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt?, rssi: Int, status: Int) {
            if (session === at && status == BluetoothGatt.GATT_SUCCESS) {
                at.lastRssi = rssi
                listener.onRssi(rssi)
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt?, c: BluetoothGattCharacteristic?, status: Int) {
            if (session === at && status != BluetoothGatt.GATT_SUCCESS) {
                listener.onLog(str(R.string.log_write_fail_fmt, describeGattStatus(status)), LogKind.ERROR)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            // 只收本次连接的数据；被替换或已关闭的旧连接发来的残留一律丢弃
            if (session === at) handleNotify(at, characteristic.uuid, value)
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt?, characteristic: BluetoothGattCharacteristic?) {
            if (session !== at) return
            val v = characteristic?.value ?: return
            handleNotify(at, characteristic.uuid, v)
        }
    }

    // ====================== 数据分发 ======================

    private fun handleNotify(at: Attempt, uuid: UUID, data: ByteArray) {
        if (data.isEmpty()) return
        if (uuid != MuseUuids.CONTROL) {
            // 正式开流之前收到的数据不采用（见 startStream）
            if (!at.dataOn) return
            // 控制通道的应答不算「有数据」：头环已经不发数据、却仍在应答命令时（旧版就是这样），
            // 看门狗会被这些应答一次次重置，只提示「数据停了」却永远不重连，界面还显示「数据流正常」
            lastDataMs = System.currentTimeMillis()
        }
        try {
            when {
                MuseUuids.isAthenaData(uuid) -> onAthenaData(data)
                uuid == MuseUuids.CONTROL -> onControl(data)
                uuid == MuseUuids.TELEMETRY -> {
                    val t = MuseProtocol.decodeLegacyTelemetry(data)
                    if (t.batteryPercent in 0f..100f) lastBattery = t.batteryPercent.toInt()
                    listener.onTelemetry(t)
                }
                uuid == MuseUuids.ACCELEROMETER -> onLegacyImu(data, isAcc = true)
                uuid == MuseUuids.GYRO -> onLegacyImu(data, isAcc = false)
                uuid == MuseUuids.PPG1 -> onLegacyPpg(0, data)
                uuid == MuseUuids.PPG2 -> onLegacyPpg(1, data)
                uuid == MuseUuids.PPG3 -> onLegacyPpg(2, data)
                MuseUuids.LEGACY_EEG_CHANNELS.contains(uuid) ->
                    onLegacyEeg(MuseUuids.LEGACY_EEG_CHANNELS.indexOf(uuid), data)
            }
        } catch (e: Exception) {
            Log.e(TAG, "notify parse error", e)
        }
    }

    private fun nowSeconds(): Double = System.currentTimeMillis() / 1000.0

    // ---- Athena ----

    private fun onAthenaData(data: ByteArray) {
        val packets = MuseProtocol.splitPackets(data)
        if (packets.isEmpty()) return
        val hostTime = nowSeconds()
        for (packet in packets) {
            for (block in MuseProtocol.blocks(packet)) {
                val cfg = MuseProtocol.SENSOR_CONFIG[block.tag] ?: continue
                when (cfg.kind) {
                    MuseProtocol.SensorCfg.KIND_EEG -> {
                        val ch = MuseProtocol.decodeAthenaEeg(block.payload, cfg.nChannels, cfg.nSamples)
                        val n = cfg.nSamples
                        val ts = DoubleArray(n)
                        val corr = eegCorrector ?: RlsCorrector(MuseProtocol.EEG_RATE, hostTime).also { eegCorrector = it }
                        corr.timestamps(n, hostTime, ts)
                        listener.onEeg(SampleBatch(ts, MuseProtocol.takeChannels(ch, 4)), auxIncluded = false)
                    }
                    MuseProtocol.SensorCfg.KIND_ACC_GYRO -> {
                        val (acc, gyro) = MuseProtocol.decodeAthenaAccGyro(block.payload, cfg.nSamples)
                        val n = cfg.nSamples
                        val ts = DoubleArray(n)
                        val corr = accCorrector ?: RlsCorrector(MuseProtocol.IMU_RATE, hostTime).also { accCorrector = it }
                        corr.timestamps(n, hostTime, ts)
                        listener.onAcc(SampleBatch(ts.copyOf(n), acc))
                        listener.onGyro(SampleBatch(ts.copyOf(n), gyro))
                    }
                    MuseProtocol.SensorCfg.KIND_OPTICS -> {
                        val ch = MuseProtocol.decodeAthenaOptics(block.payload, block.tag, cfg.nChannels, cfg.nSamples)
                        val n = cfg.nSamples
                        val ts = DoubleArray(n)
                        val corr = opticsCorrector ?: RlsCorrector(MuseProtocol.OPTICS_RATE, hostTime).also { opticsCorrector = it }
                        corr.timestamps(n, hostTime, ts)
                        listener.onOptics(SampleBatch(ts, ch))
                    }
                    MuseProtocol.SensorCfg.KIND_BATTERY -> {
                        val pct = MuseProtocol.decodeAthenaBattery(block.payload)
                        if (pct >= 0) {
                            lastBattery = pct
                            listener.onBattery(pct)
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    // ---- Legacy ----

    private fun onLegacyEeg(chIndex: Int, packet: ByteArray) {
        if (packet.size < 20) return
        val (tm, values) = MuseProtocol.decodeLegacyEeg(packet)
        System.arraycopy(values, 0, legacyEeg[chIndex], 0, values.size)
        legacyEegArrival[chIndex] = nowSeconds()
        if (chIndex != EEG_COMPLETE_IDX_LEGACY) return

        val hostTime = legacyEegArrival.min()
        val n = MuseProtocol.LEGACY_EEG_SAMPLES
        val ts = DoubleArray(n)
        if (legacyEegLastTm != -1) {
            val delta = tm - legacyEegLastTm
            if (delta != 1 && delta != -65535) {
                legacyEegSampleIndex += n.toLong() * (delta + 1)
            }
        }
        legacyEegLastTm = tm
        val corr = eegCorrector ?: RlsCorrector(MuseProtocol.EEG_RATE, hostTime).also { eegCorrector = it }
        corr.advanceTo(legacyEegSampleIndex)
        corr.timestamps(n, hostTime, ts)
        legacyEegSampleIndex += n
        listener.onEeg(SampleBatch(ts, legacyEeg.map { it.copyOf() }.toTypedArray()), auxIncluded = true)
        for (i in legacyEegArrival.indices) legacyEegArrival[i] = Double.MAX_VALUE
    }

    private fun onLegacyImu(packet: ByteArray, isAcc: Boolean) {
        if (packet.size < 20) return
        val scale = if (isAcc) MuseProtocol.LEGACY_ACC_SCALE else MuseProtocol.LEGACY_GYRO_SCALE
        val (_, samples) = MuseProtocol.decodeLegacyImu(packet, scale)
        val n = MuseProtocol.LEGACY_IMU_SAMPLES
        val hostTime = nowSeconds()
        val ts = DoubleArray(n)
        if (isAcc) {
            val corr = accCorrector ?: RlsCorrector(MuseProtocol.IMU_RATE, hostTime).also { accCorrector = it }
            corr.timestamps(n, hostTime, ts)
            listener.onAcc(SampleBatch(ts, samples))
        } else {
            val corr = gyroCorrector ?: RlsCorrector(MuseProtocol.IMU_RATE, hostTime).also { gyroCorrector = it }
            corr.timestamps(n, hostTime, ts)
            listener.onGyro(SampleBatch(ts, samples))
        }
    }

    private fun onLegacyPpg(chIndex: Int, packet: ByteArray) {
        if (packet.size < 20) return
        val (tm, counts) = MuseProtocol.decodeLegacyPpg(packet)
        for (i in counts.indices) legacyPpg[chIndex][i] = counts[i].toFloat()
        if (chIndex != PPG_COMPLETE_IDX_LEGACY) return
        val hostTime = nowSeconds()
        val n = MuseProtocol.LEGACY_PPG_SAMPLES
        val ts = DoubleArray(n)
        if (legacyPpgLastTm != -1) {
            val delta = tm - legacyPpgLastTm
            if (delta != 1 && delta != -65535) {
                legacyPpgSampleIndex += n.toLong() * (delta + 1)
            }
        }
        legacyPpgLastTm = tm
        val corr = ppgCorrector ?: RlsCorrector(64.0, hostTime).also { ppgCorrector = it }
        corr.advanceTo(legacyPpgSampleIndex)
        corr.timestamps(n, hostTime, ts)
        legacyPpgSampleIndex += n
        listener.onPpg(SampleBatch(ts, legacyPpg.map { it.copyOf() }.toTypedArray()))
    }

    // ---- 控制通道 ----

    private fun onControl(data: ByteArray) {
        val msg = controlAssembler.feed(data) ?: return
        Log.d(TAG, "control: $msg")
        listener.onControlMessage(msg)
        // 尝试提取设备信息（JSON 或键值对）
        parseDeviceInfo(msg)
    }

    private fun parseDeviceInfo(msg: String) {
        try {
            val json = org.json.JSONObject(msg)
            fun opt(k: String) = if (json.has(k) && !json.isNull(k)) json.get(k).toString() else null
            deviceInfo = DeviceInfo(
                name = opt("hn") ?: deviceInfo.name,
                serial = opt("sn") ?: deviceInfo.serial,
                firmware = opt("fw") ?: deviceInfo.firmware,
                hardware = opt("hw") ?: deviceInfo.hardware,
                preset = opt("ps") ?: deviceInfo.preset,
            )
            json.optInt("bp", -1).takeIf { it >= 0 }?.let {
                lastBattery = it
                listener.onBattery(it)
            }
        } catch (_: Exception) {
            // 非 JSON 回复，忽略
        }
    }

    private fun resetStreamState() {
        eegCorrector = null; accCorrector = null; gyroCorrector = null
        ppgCorrector = null; opticsCorrector = null
        legacyEegLastTm = -1; legacyEegSampleIndex = 0
        legacyPpgLastTm = -1; legacyPpgSampleIndex = 0
        for (i in legacyEegArrival.indices) legacyEegArrival[i] = Double.MAX_VALUE
    }
}
