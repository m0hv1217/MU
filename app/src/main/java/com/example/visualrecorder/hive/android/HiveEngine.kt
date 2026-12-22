package com.example.visualrecorder.hive.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import com.example.visualrecorder.MuApplication
import com.example.visualrecorder.ai.ModelStore
import com.example.visualrecorder.hive.HiveBatteryUi
import com.example.visualrecorder.hive.HiveCapsDetailUi
import com.example.visualrecorder.hive.HiveCapsLimitUi
import com.example.visualrecorder.hive.HiveCapsServiceUi
import com.example.visualrecorder.hive.HiveDiscoveredUi
import com.example.visualrecorder.hive.HiveIdentityUi
import com.example.visualrecorder.hive.HiveNodeRowUi
import com.example.visualrecorder.hive.HiveOpsAccessUi
import com.example.visualrecorder.hive.HiveOutgoingUi
import com.example.visualrecorder.hive.HivePendingUi
import com.example.visualrecorder.hive.HiveStatusUi
import com.example.visualrecorder.hive.HiveTrustUi
import com.example.visualrecorder.hive.HiveUiState
import com.example.visualrecorder.hive.core.AuditLog
import com.example.visualrecorder.hive.core.CounterStore
import com.example.visualrecorder.hive.core.EventView
import com.example.visualrecorder.hive.core.FileInfo
import com.example.visualrecorder.hive.core.HiveBackoffPolicy
import com.example.visualrecorder.hive.core.HiveCaps
import com.example.visualrecorder.hive.core.HiveCapsInputs
import com.example.visualrecorder.hive.core.HiveCapsSummary
import com.example.visualrecorder.hive.core.HiveCrypto
import com.example.visualrecorder.hive.core.HiveException
import com.example.visualrecorder.hive.core.HiveJson
import com.example.visualrecorder.hive.core.HiveNodeStatusDecision
import com.example.visualrecorder.hive.core.HiveNodeTable
import com.example.visualrecorder.hive.core.HiveOps
import com.example.visualrecorder.hive.core.HiveOpsProtocol
import com.example.visualrecorder.hive.core.HivePairingManager
import com.example.visualrecorder.hive.core.HivePortStore
import com.example.visualrecorder.hive.core.HiveProtocol
import com.example.visualrecorder.hive.core.HiveStatus
import com.example.visualrecorder.hive.core.HiveStatements
import com.example.visualrecorder.hive.core.HiveStatusInput
import com.example.visualrecorder.hive.core.HiveStore
import com.example.visualrecorder.hive.core.OpsReply
import com.example.visualrecorder.hive.core.TrustStore
import com.example.visualrecorder.power.PowerGuard
import com.example.visualrecorder.power.PowerGuardSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * 蜂群 HiveLink v0 进程级管理器（纯后台线程；不依赖 Compose）。
 *
 * - 独立于旧 ShareServer / /api/v1 接口 / 8899–8909；
 * - 主端口 8950–8959（先复用 port.json），配对端口窗口内系统分配，UDP 8931；
 * - 每次请求复核信任、撤销即时断连、TLS 1.3 mTLS + SPKI 固定；
 * - node_status 与 PowerGuard 联动：暂停 → maintenance + 停广播 + 关配对窗。
 */
class HiveEngine(
    private val app: MuApplication,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val appContext: Context = app.applicationContext
    val dataDir: File = File(appContext.filesDir, "hive")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(HiveUiState())
    val state: StateFlow<HiveUiState> = _state.asStateFlow()

    private val tlsCheck = HiveTls.checkSupport()
    private val lifecycleLock = Any()
    private val ownStatementLock = Any()
    private val registry = HiveConnectionRegistry()

    @Volatile private var _enabled = false
    @Volatile private var _wantedEnabled = false
    val enabled: Boolean get() = _enabled
    @Volatile private var starting = false
    @Volatile private var busyFlag = false
    @Volatile private var lastError: String? = null
    @Volatile private var lastMessage: String? = null
    @Volatile private var lastMessageExpiresAtMs = 0L
    private val messageLock = Any()
    private var messageClearJob: Job? = null
    private var messageSeq = 0L

    @Volatile private var identity: HiveIdentityData? = null
    @Volatile private var trustStore: TrustStore? = null
    @Volatile private var counterStore: CounterStore? = null
    @Volatile private var audit: AuditLog? = null
    @Volatile private var ops: HiveOps? = null
    @Volatile private var capsDetail: HiveCapsDetailUi? = null
    @Volatile private var capsDetailSeq = 0L
    @Volatile private var accessLog: List<HiveOpsAccessUi> = emptyList()
    private val opsAuthExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Hive-OpsAuth").apply { isDaemon = true }
    }
    @Volatile private var caps: LinkedHashMap<String, Any?> = LinkedHashMap()
    @Volatile private var capsRevision = 0
    @Volatile private var capsDigest = ""
    @Volatile private var pairing: HivePairingManager? = null
    @Volatile private var discovery: HiveDiscovery? = null
    @Volatile private var mainServer: HiveMainServer? = null
    @Volatile private var pairServer: HivePairServer? = null
    @Volatile private var nodeTable: HiveNodeTable? = null
    @Volatile private var serverContext: SSLContext? = null
    @Volatile private var mainPort = 0
    @Volatile private var engineStartedAtMs = 0L
    @Volatile private var signingHalted = false
    @Volatile private var lastNodeStatus = ""
    @Volatile private var statusSince = 0L
    @Volatile private var ownStatement: LinkedHashMap<String, Any?>? = null
    private var tickerJob: Job? = null
    private val peerSync = ConcurrentHashMap<String, PeerSyncState>()
    private val capsFetch = ConcurrentHashMap<String, CapsFetchState>()
    private val activePairRetries = ConcurrentHashMap.newKeySet<String>()

    private class PeerSyncState {
        @Volatile var nextAttemptAtMs: Long = 0L
        @Volatile var backoffMs: Long = 1_000L
        @Volatile var syncing: Boolean = false
        @Volatile var session: HiveTlsClient? = null
        val since = HashMap<String, Long>()
    }

    private class CapsFetchState {
        @Volatile var nextAttemptAtMs: Long = 0L
        @Volatile var backoffMs: Long = 2_000L
        @Volatile var inFlight: Boolean = false
        @Volatile var targetRevision: Int = -1
    }

    private val log: (String, Throwable?) -> Unit = { msg, t ->
        runCatching {
            if (t == null) android.util.Log.i("Hive", msg)
            else android.util.Log.w("Hive", msg, t)
        }
    }

    init {
        // 电量守护快照变化 → node_status / UDP 广播 / 配对窗联动
        scope.launch {
            app.powerGuard.snapshot.collect { snap -> onPowerGuardSnapshot(snap) }
        }
        // 冷启动且蜂群关闭时，也把磁盘上已有的公开身份读出来显示（S2）
        refreshUi()
    }

    private companion object {
        /** 顶部提示条存活时间：8–10 秒自动消失，避免配对/重置等状态提示长期残留。 */
        const val MESSAGE_TTL_MS = 9_000L
    }

    /** 页面打开时重新从磁盘读公开身份（不创建身份、不碰私钥）。 */
    fun onScreenOpened() {
        refreshUi()
    }

    /** 顶部提示条统一入口：替换旧消息并自动过期，过期后通过 StateFlow 刷新到 UI。 */
    private fun postMessage(text: String, ttlMs: Long = MESSAGE_TTL_MS) {
        val ttl = ttlMs.coerceAtLeast(1L)
        val expiresAt = clock() + ttl
        synchronized(messageLock) {
            val seq = ++messageSeq
            lastMessage = text
            lastMessageExpiresAtMs = expiresAt
            messageClearJob?.cancel()
            messageClearJob = scope.launch {
                delay(ttl)
                var cleared = false
                synchronized(messageLock) {
                    if (messageSeq == seq && lastMessage == text) {
                        messageSeq++
                        lastMessage = null
                        lastMessageExpiresAtMs = 0L
                        cleared = true
                    }
                }
                if (cleared) refreshUi()
            }
        }
    }

    private fun clearMessage() {
        synchronized(messageLock) {
            messageSeq++
            messageClearJob?.cancel()
            messageClearJob = null
            lastMessage = null
            lastMessageExpiresAtMs = 0L
        }
    }

    // ---------------- 启停 ----------------

    fun start() {
        if (!tlsCheck.supported) {
            lastError = tlsCheck.message ?: "TLS 1.3 不可用"
            refreshUi()
            return
        }
        synchronized(lifecycleLock) {
            _wantedEnabled = true
            if (_enabled || starting) return
            starting = true
        }
        busyFlag = true
        lastError = null
        clearMessage()
        refreshUi()
        scope.launch { startInternal() }
    }

    private fun startInternal() {
        try {
            if (!tlsCheck.supported) throw HiveException("unavailable", tlsCheck.message ?: "TLS 1.3 不可用")
            if (!dataDir.exists()) dataDir.mkdirs()

            val ident = HiveIdentityManager.loadOrCreate(appContext, dataDir, null, log)
            identity = ident
            val ts = TrustStore(dataDir, log)
            trustStore = ts
            val au = AuditLog(dataDir)
            audit = au
            val cs = CounterStore(dataDir, ident.nodeId, log)
            counterStore = cs
            // /hive/v0/ops：实例常驻以保留每 peer 限速窗口；trustOps/audit/events 每次调用实时读取
            ops = HiveOps(
                clock = clock,
                trustOps = { peerId -> trustStore?.getAllowedOps(peerId) ?: emptyList() },
                events = { loadEventViews() },
                thumb = { id -> renderOpsThumb(id) },
                audit = { fields -> audit?.write("ops", fields) },
                fileInfo = { id -> resolveOpsFileInfo(id) },
                fileRead = { id, offset, length -> readOpsFile(id, offset, length) },
                media = HiveMedia(app),
                screen = ScreenBoardHub
            )
            capsDetail = null
            capsDetailSeq++
            accessLog = emptyList()

            val resolved = HiveCaps.resolveAndPersist(dataDir, collectCapsInputs())
            caps = resolved.caps
            capsRevision = resolved.revision
            capsDigest = resolved.digest
            if (resolved.changed) {
                au.write("caps_changed", linkedMapOf("caps_revision" to resolved.revision, "caps_digest" to resolved.digest))
            }

            nodeTable = HiveNodeTable(
                selfNodeId = ident.nodeId,
                trustStore = ts,
                nowFn = clock,
                dataDir = dataDir,
                log = { msg -> log(msg, null) }
            )
            capsFetch.clear()
            serverContext = HiveTls.mainServerContext(ident, ts)

            // 主端口：先读 port.json，再 8950–8959 扫
            val saved = HivePortStore.read(dataDir)
            val candidates = ArrayList<Int>()
            if (saved != null) candidates.add(saved)
            for (p in 8950..8959) if (p !in candidates) candidates.add(p)
            var srv: HiveMainServer? = null
            for (p in candidates) {
                srv = HiveMainServer.tryStart(
                    port = p,
                    contextProvider = { serverContext ?: throw IllegalStateException("TLS context 未就绪") },
                    trustStore = ts,
                    registry = registry,
                    handler = ::handleMainRequest,
                    log = log
                )
                if (srv != null) break
            }
            val startedServer = srv ?: throw HiveException("unavailable", "8950–8959 主端口全部被占用")
            mainServer = startedServer
            mainPort = startedServer.port
            if (saved != mainPort) {
                HivePortStore.write(dataDir, mainPort)
                au.write("port_changed", linkedMapOf("old_port" to saved, "new_port" to mainPort))
            }

            val pm = HivePairingManager(
                selfNodeId = ident.nodeId,
                nameProvider = { identity?.name ?: ident.name },
                selfKeyVersion = ident.keyVersion,
                selfPublicKeyB64 = ident.identityPublicKeyB64,
                selfFingerprint = ident.keyFingerprint,
                selfCertPem = ident.certPem,
                mainPortProvider = { mainPort },
                privateKey = ident.privateKey,
                trustWriter = { rec ->
                    ts.upsertTrusted(rec)
                    // G1：B 侧 pair/accept 写信任（以及 A 侧 completeOutgoing）时立即覆盖旧提示，
                    // 不再残留「已确认，等待对方提交签名」。
                    val peerName = (rec["peer_name"] as? String)?.trim().orEmpty().ifBlank { "对端" }
                    lastError = null
                    postMessage("配对成功：已信任 $peerName")
                    onTrustChangedInternal()
                },
                onChange = { refreshUi() },
                nowFn = clock
            )
            pairing = pm

            val disc = HiveDiscovery(
                selfNodeIdProvider = { identity?.nodeId ?: "" },
                fieldsProvider = { buildAnnounceFields() },
                discoveryPort = 8931,
                nowFn = clock,
                log = log
            )
            discovery = disc

            engineStartedAtMs = clock()
            signingHalted = false
            lastNodeStatus = ""
            statusSince = engineStartedAtMs
            ownStatement = null
            peerSync.clear()

            val now = clock()
            val dec = computeDecision(now).first
            lastNodeStatus = dec.nodeStatus
            statusSince = now
            getOwnStatement(forceNew = true)

            disc.setAnnounceEnabled(!app.powerGuard.isPaused())
            disc.start()

            _enabled = true
            starting = false
            busyFlag = false
            lastError = null
            clearMessage()
            startTicker()
            refreshUi()
        } catch (e: Exception) {
            log("蜂群启动失败", e)
            cleanupNetwork()
            _enabled = false
            _wantedEnabled = false
            starting = false
            busyFlag = false
            lastError = "蜂群启动失败：${e.message ?: e.javaClass.simpleName}"
            refreshUi()
        }
    }

    fun stop() {
        _wantedEnabled = false
        synchronized(lifecycleLock) {
            if (!_enabled && !starting) {
                refreshUi()
                return
            }
            starting = false
        }
        busyFlag = true
        refreshUi()
        scope.launch {
            try {
                runCatching { sendByeToAll(1500L) }
                cleanupNetwork()
                _enabled = false
                starting = false
                busyFlag = false
                lastError = null
                postMessage("蜂群已关闭")
                refreshUi()
            } catch (e: Exception) {
                cleanupNetwork()
                _enabled = false
                starting = false
                busyFlag = false
                clearMessage()
                lastError = "关闭蜂群失败：${e.message}"
                refreshUi()
            }
        }
    }

    private fun cleanupNetwork() {
        tickerJob?.cancel()
        tickerJob = null
        ops = null
        capsDetail = null
        capsDetailSeq++
        runCatching { pairServer?.stop() }
        pairServer = null
        runCatching { pairing?.closeWindow() }
        runCatching { discovery?.stop() }
        discovery = null
        runCatching { mainServer?.stop() }
        mainServer = null
        registry.closeAll()
        for (st in peerSync.values) {
            runCatching { st.session?.close() }
            st.session = null
        }
        peerSync.clear()
        capsFetch.clear()
        _enabled = false
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch { tickerLoop() }
    }

    private suspend fun tickerLoop() {
        var lastSlowTick = 0L
        while (currentCoroutineContext().isActive) {
            try {
                val now = clock()
                val pm = pairing
                if (pm != null && pm.tick(now)) {
                    if (!pm.windowOpen(now) && pairServer != null) {
                        runCatching { pairServer?.stop() }
                        pairServer = null
                        discovery?.announceNow()
                    }
                }
                if (identity != null) updateNodeStatus(now)
                if (_enabled) {
                    getOwnStatement(false)
                    if (now - lastSlowTick >= 30_000L) {
                        lastSlowTick = now
                        refreshCapsIfChanged()
                    }
                    val trusted = trustStore?.listTrusted() ?: emptyList()
                    for (rec in trusted) {
                        val pid = rec["peer_node_id"] as? String ?: continue
                        val st = peerSync.getOrPut(pid) { PeerSyncState() }
                        if (!st.syncing && now >= st.nextAttemptAtMs) {
                            st.syncing = true
                            scope.launch { runPeerSync(pid, st) }
                        }
                    }
                    for (st in peerSync.values) {
                        val s = st.session
                        if (s != null && s.isConnected && (now - s.lastRequestAt > HiveProtocol.IDLE_SESSION_MS || now - s.connectedAt > HiveProtocol.MAX_SESSION_MS)) {
                            runCatching { s.close() }
                            st.session = null
                        }
                    }
                    // 能力表：待取回的已信任直连邻居 → 后台异步 GET /hive/v0/caps（不阻塞 table/sync）
                    for (rec in trusted) {
                        val pid = rec["peer_node_id"] as? String ?: continue
                        val target = nodeTable?.pendingCaps(pid) ?: continue
                        val cs = capsFetch.getOrPut(pid) { CapsFetchState() }
                        if (cs.targetRevision != target.revision) {
                            cs.targetRevision = target.revision
                            cs.nextAttemptAtMs = 0L
                            cs.backoffMs = 2_000L
                        }
                        if (!cs.inFlight && now >= cs.nextAttemptAtMs) {
                            cs.inFlight = true
                            scope.launch { runCapsFetch(pid, target, cs) }
                        }
                    }
                    // 直连邻居链路变 suspect/down 时，经它看的 relayed 行置 unknown
                    runCatching { nodeTable?.markRelaysForStaleLinks(now) }
                }
                refreshUi()
                delay(500)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("蜂群定时器异常", e)
                delay(1000)
            }
        }
    }
    // ---------------- 电量守护联动 / 状态 ----------------

    private fun onPowerGuardSnapshot(snap: PowerGuardSnapshot) {
        try {
            if (identity == null) {
                refreshUi()
                return
            }
            if (snap.paused) {
                if (pairServer != null || pairing?.windowOpen(clock()) == true) {
                    closePairWindowInternal(announce = false)
                    // G1：电量守护自动关配对窗时覆盖旧的「配对窗口已打开（120 秒）」
                    postMessage("配对窗口已关闭（电量守护暂停）")
                }
                discovery?.setAnnounceEnabled(false)
            } else if (_enabled) {
                discovery?.setAnnounceEnabled(true)
                discovery?.announceNow()
            }
            updateNodeStatus(clock())
            refreshUi()
        } catch (e: Exception) {
            log("电量守护联动异常", e)
        }
    }

    private fun collectCapsInputs(): HiveCapsInputs {
        val pm = appContext.packageManager
        val hasCameraPerm = ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val hasAudioPerm = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasCameraHw = runCatching { pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }.getOrDefault(false)
        val hasMicHw = runCatching { pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) }.getOrDefault(false)
        val names = runCatching { ModelStore(appContext).list().map { it.name.lowercase() } }.getOrDefault(emptyList())
        val yolo = names.any { it.endsWith(".onnx") && it.contains("yolo") }
        val faceDetect = names.any { it.endsWith(".onnx") && (it.contains("det_") || it.contains("scrfd") || it.contains("face")) }
        val faceRecog = names.any { it.endsWith(".onnx") && (it.contains("w600k") || it.contains("arcface") || it.contains("embed")) }
        val voice = names.any {
            it.endsWith(".onnx") && (it.contains("campplus") || it.contains("speaker") || it.contains("3dspeaker") || it.contains("cam++"))
        }
        val notifications = runCatching {
            appContext.getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled() ?: false
        }.getOrDefault(false)
        return HiveCapsInputs(
            cameraPermission = hasCameraPerm,
            recordAudioPermission = hasAudioPerm,
            cameraHardware = hasCameraHw,
            microphoneHardware = hasMicHw,
            yoloModelPresent = yolo,
            faceDetectModelPresent = faceDetect,
            faceRecognizeModelPresent = faceRecog,
            voiceModelPresent = voice,
            notificationsEnabled = notifications
        )
    }

    private fun refreshCapsIfChanged() {
        try {
            if (identity == null || caps.isEmpty()) return
            val inputs = collectCapsInputs()
            val candidate = HiveCaps.build(inputs, capsRevision.coerceAtLeast(1))
            val candDigest = candidate["caps_digest"] as? String ?: return
            if (candDigest == capsDigest) return
            val resolved = HiveCaps.resolveAndPersist(dataDir, inputs)
            caps = resolved.caps
            capsRevision = resolved.revision
            capsDigest = resolved.digest
            audit?.write("caps_changed", linkedMapOf("caps_revision" to capsRevision, "caps_digest" to capsDigest))
            // caps 变化 → 需要新声明（counter +1）
            getOwnStatement(false)
            triggerSyncAll()
            refreshUi()
        } catch (e: Exception) {
            log("重算能力表失败", e)
        }
    }

    private fun storageFreeBytes(): Long {
        return runCatching { StatFs(appContext.filesDir.absolutePath).availableBytes }.getOrDefault(0L)
    }

    private fun computeDecision(now: Long): Pair<HiveNodeStatusDecision, HiveStatusInput> {
        val snap = app.powerGuard.snapshot.value
        val reading = runCatching { PowerGuard.readBattery(appContext) }.getOrNull()
        val services = HiveJson.asMap(caps["services"])
        val camState = HiveJson.asMap(services?.get("vision.camera"))?.get("state") as? String
        val micState = HiveJson.asMap(services?.get("audio.mic"))?.get("state") as? String
        val input = HiveStatusInput(
            counterRollbackHalted = signingHalted,
            powerGuardPaused = snap.paused,
            powerGuardPauseReason = snap.pauseReason?.text,
            engineStartedAtMs = engineStartedAtMs,
            nowMs = now,
            cameraState = camState,
            micState = micState,
            batteryLevel = reading?.level ?: snap.level,
            batteryCharging = reading?.charging ?: snap.charging,
            temperatureC = reading?.temperatureC ?: snap.temperatureC,
            storageFreeBytes = storageFreeBytes(),
            busy = false,
            statusSince = statusSince
        )
        return HiveStatus.compute(input) to input
    }

    private fun updateNodeStatus(now: Long) {
        if (identity == null) return
        val dec = computeDecision(now).first
        if (lastNodeStatus.isEmpty()) {
            lastNodeStatus = dec.nodeStatus
            if (statusSince == 0L) statusSince = now
            return
        }
        if (dec.nodeStatus != lastNodeStatus) {
            lastNodeStatus = dec.nodeStatus
            statusSince = now
            audit?.write("node_status_changed", linkedMapOf("node_status" to dec.nodeStatus, "pause_reason" to dec.pauseReason))
            getOwnStatement(false)
            triggerSyncAll()
        }
    }

    private fun ownCounter(): Long {
        val stmtCounter = HiveJson.asLong(ownStatement?.get("counter"))
        if (stmtCounter != null) return stmtCounter
        return counterStore?.current ?: 0L
    }

    /** 声明生成：先 counter 落盘（fsync）再签；仅在状态/名称/能力表变化或剩余 TTL<60s 时重新签发。 */
    private fun getOwnStatement(forceNew: Boolean): LinkedHashMap<String, Any?>? {
        synchronized(ownStatementLock) {
            if (signingHalted) return null
            val ident = identity ?: return null
            val cs = counterStore ?: return null
            val now = clock()
            val dec = computeDecision(now).first
            val current = ownStatement
            var needsNew = forceNew || current == null
            if (current != null) {
                if (current["node_status"] != dec.nodeStatus) needsNew = true
                if (current["name"] != ident.name) needsNew = true
                if (current["caps_digest"] != capsDigest) needsNew = true
                val curRev = HiveJson.asLong(current["caps_revision"]) ?: -1L
                if (curRev != capsRevision.toLong()) needsNew = true
                val exp = HiveJson.asLong(current["expires_at"]) ?: 0L
                if (exp - now < 60_000L) needsNew = true
            }
            if (needsNew) {
                val counter = cs.next() // 先落盘 fsync
                val issued = now
                val expires = issued + HiveCrypto.STATEMENT_TTL_MS
                val signed = HiveStatements.signStatement(
                    privateKey = ident.privateKey,
                    identityPublicKeyB64 = ident.identityPublicKeyB64,
                    keyFingerprint = ident.keyFingerprint,
                    originNodeId = ident.nodeId,
                    bootId = ident.bootId,
                    counter = counter,
                    name = ident.name,
                    nodeStatus = dec.nodeStatus,
                    keyVersion = ident.keyVersion,
                    caps = caps,
                    issuedAt = issued,
                    expiresAt = expires
                )
                ownStatement = signed
            }
            val stmt = ownStatement ?: return null
            val copy = LinkedHashMap<String, Any?>()
            for ((k, v) in stmt) copy[k] = HiveJson.deepCopy(v)
            return copy
        }
    }

    private fun observeSeen(peerId: String, seen: Map<String, Any?>) {
        val selfId = identity?.nodeId ?: return
        val remote = HiveJson.asLong(seen[selfId]) ?: return
        val local = ownCounter()
        if (remote <= local) return
        if (signingHalted) return
        signingHalted = true
        audit?.write(
            "counter_rollback",
            linkedMapOf("peer_node_id" to peerId, "local_counter" to local, "seen_counter" to remote)
        )
        log("检测到 counter 回滚：对端记录 $remote > 本机 $local，停止签名并进入 maintenance", null)
        updateNodeStatus(clock())
        refreshUi()
    }

    private fun triggerSyncAll() {
        val trusted = trustStore?.listTrusted() ?: return
        for (rec in trusted) {
            val pid = rec["peer_node_id"] as? String ?: continue
            val st = peerSync.getOrPut(pid) { PeerSyncState() }
            st.nextAttemptAtMs = 0L
        }
    }

    private fun rebuildServerContext() {
        try {
            val ident = identity ?: return
            val ts = trustStore ?: return
            serverContext = HiveTls.mainServerContext(ident, ts)
        } catch (e: Exception) {
            log("重建 TLS 信任表失败", e)
        }
    }

    private fun onTrustChangedInternal() {
        rebuildServerContext()
        triggerSyncAll()
        refreshUi()
    }
    // ---------------- 主端口请求路由（先鉴权由 HiveMainServer 完成） ----------------

    private fun handleMainRequest(
        peerId: String,
        req: HiveHttpRequest,
        remoteIp: String,
        peerSocket: SSLSocket
    ): HiveMainReply {
        val now = clock()
        val path = req.path
        // M6：/hive/v0/ops 节点表落盘节流 5s（内存仍每请求更新）；其它路径照旧每次落盘
        nodeTable?.recordPeerTraffic(
            peerId,
            now,
            remoteIp,
            null,
            persistIntervalMs = if (path == HiveProtocol.PATH_OPS) 5_000L else 0L
        )
        if (HiveProtocol.isReservedMainPath(path)) {
            throw HiveException("not_found", "v0 不提供该接口")
        }
        if (req.method == "GET") {
            return when (path) {
                HiveProtocol.PATH_WHOAMI -> HiveMainReply(200, HiveProtocol.envelope(whoamiBody()))
                HiveProtocol.PATH_PING -> HiveMainReply(200, HiveProtocol.envelope(pingBody()))
                HiveProtocol.PATH_CAPS -> HiveMainReply(200, HiveProtocol.envelope(capsSnapshot()))
                HiveProtocol.PATH_TABLE -> HiveMainReply(200, HiveProtocol.envelope(tableBody()))
                else -> throw HiveException("not_found", "接口不存在")
            }
        }
        if (req.method == "POST") {
            if (path == HiveProtocol.PATH_OPS) {
                val handler = ops ?: throw HiveException("unavailable", "蜂群尚未就绪")
                return when (val r = handler.handleBytes(peerId, req.body)) {
                    is OpsReply.Json -> HiveMainReply(200, HiveProtocol.envelope(r.envelopeBody()))
                    is OpsReply.Binary -> HiveMainReply(200, rawBytes = r.bytes, contentType = r.contentType, extraHeaders = r.headers)
                    is OpsReply.Error -> throw r.toException()
                }
            }
            val body = HiveProtocol.parseBodyBytes(req.body)
            return when (path) {
                HiveProtocol.PATH_TABLE_SYNC -> HiveMainReply(200, HiveProtocol.envelope(handleTableSync(peerId, body)))
                HiveProtocol.PATH_BYE -> {
                    handleBye(peerId)
                    HiveMainReply(200, HiveProtocol.envelope(linkedMapOf("ok" to true, "ts" to clock())), close = true)
                }
                HiveProtocol.PATH_REVOKE -> {
                    val res = handleRevokeReceived(peerId, body, peerSocket)
                    HiveMainReply(200, HiveProtocol.envelope(res), close = true)
                }
                else -> throw HiveException("not_found", "接口不存在")
            }
        }
        throw HiveException("not_found", "接口不存在")
    }

    private fun whoamiBody(): LinkedHashMap<String, Any?> {
        val ident = identity ?: throw HiveException("unavailable", "蜂群身份尚未就绪")
        val now = clock()
        val (dec, input) = computeDecision(now)
        val since = if (statusSince == 0L) now else statusSince
        val statusObj = HiveStatus.buildStatusObject(dec, input, since)
        val cs = capsSnapshot()
        return linkedMapOf(
            "node_id" to ident.nodeId,
            "boot_id" to ident.bootId,
            "proto" to HiveCrypto.PROTO,
            "name" to ident.name,
            "key_version" to ident.keyVersion,
            "key_fingerprint" to ident.keyFingerprint,
            "identity_public_key" to ident.identityPublicKeyB64,
            "key_storage" to ident.keyStorage,
            "created_at" to ident.createdAt,
            "node_status" to dec.nodeStatus,
            "status" to statusObj,
            "caps_schema_version" to cs["caps_schema_version"],
            "caps_revision" to cs["caps_revision"],
            "caps_digest" to cs["caps_digest"]
        )
    }

    private fun pingBody(): LinkedHashMap<String, Any?> {
        val dec = computeDecision(clock()).first
        return linkedMapOf(
            "ok" to true,
            "ts" to clock(),
            "node_status" to dec.nodeStatus
        )
    }

    private fun capsSnapshot(): LinkedHashMap<String, Any?> {
        val copy = LinkedHashMap<String, Any?>()
        for ((k, v) in caps) copy[k] = HiveJson.deepCopy(v)
        if (copy["caps_digest"] == null) copy["caps_digest"] = HiveCaps.computeCapsDigest(copy)
        return copy
    }

    private fun nodesList(): ArrayList<LinkedHashMap<String, Any?>> {
        val ident = identity ?: return ArrayList()
        val ts = trustStore
        val table = nodeTable
        val now = clock()
        val dec = computeDecision(now).first
        val ownStmt = getOwnStatement(false)
        val out = ArrayList<LinkedHashMap<String, Any?>>()
        out.add(
            linkedMapOf(
                "node_id" to ident.nodeId,
                "name" to ident.name,
                "addrs" to emptyList<Any?>(),
                "trust" to "trusted",
                "trust_status" to "trusted",
                "signature_valid" to (ownStmt != null),
                "identity_verified" to true,
                "node_status" to dec.nodeStatus,
                "link_status" to "up",
                "session_status" to "active",
                "source" to linkedMapOf("kind" to "local", "hops" to 0L),
                "statement" to ownStmt,
                "observed_at" to now,
                "local_expiry" to ownStmt?.get("expires_at"),
                "local_ttl" to HiveCrypto.STATEMENT_TTL_MS,
                "accepted_counter" to ownCounter(),
                "conflict" to false,
                "caps_revision" to capsRevision,
                "caps_digest" to capsDigest,
                "caps_schema_version" to (HiveJson.asInt(caps["caps_schema_version"]) ?: HiveCaps.CAPS_SCHEMA_VERSION),
                "caps_conflict" to false,
                "caps_verified_revision" to capsRevision,
                "caps_verified_digest" to capsDigest,
                "caps_verified_schema_version" to (HiveJson.asInt(caps["caps_schema_version"]) ?: HiveCaps.CAPS_SCHEMA_VERSION),
                "is_self" to true
            )
        )
        val peers = ArrayList<LinkedHashMap<String, Any?>>()
        table?.effectiveRows(now)?.let { peers.addAll(it) }
        val seenIds = peers.mapNotNull { it["node_id"] as? String }.toHashSet()
        if (ts != null) {
            for (rec in ts.listRecords()) {
                val nid = rec["peer_node_id"] as? String ?: continue
                if (nid == ident.nodeId || nid in seenIds) continue
                val addrs = ArrayList<Any?>()
                val addr = rec["peer_address"] as? String
                val port = HiveJson.asInt(rec["peer_port"])
                if (!addr.isNullOrBlank()) addrs.add(if (port != null) "$addr:$port" else addr)
                peers.add(
                    linkedMapOf(
                        "node_id" to nid,
                        "name" to ((rec["peer_name"] as? String)?.ifBlank { nid.take(8) } ?: nid.take(8)),
                        "addrs" to addrs,
                        "trust" to (rec["trust_status"] ?: "unknown"),
                        "trust_status" to (rec["trust_status"] ?: "unknown"),
                        "signature_valid" to null,
                        "identity_verified" to (rec["trust_status"] == "trusted"),
                        "node_status" to "unknown",
                        "link_status" to "unknown",
                        "session_status" to "none",
                        "source" to linkedMapOf("kind" to "direct", "hops" to 0L),
                        "statement" to null,
                        "observed_at" to (HiveJson.asLong(rec["paired_at"]) ?: now),
                        "local_expiry" to null,
                        "local_ttl" to null,
                        "accepted_counter" to null,
                        "conflict" to false,
                        "caps_revision" to null,
                        "caps_digest" to null,
                        "caps_schema_version" to null,
                        "caps_conflict" to false
                    )
                )
            }
        }
        peers.sortBy { (it["node_id"] as? String) ?: "" }
        out.addAll(peers)
        return out
    }

    private fun tableBody(): LinkedHashMap<String, Any?> {
        val nodes = nodesList()
        return linkedMapOf(
            "nodes" to nodes,
            "table" to HiveJson.deepCopy(nodes),
            "seen" to (nodeTable?.seenMap(ownCounter()) ?: linkedMapOf()),
            "updated_at" to clock()
        )
    }

    private fun handleTableSync(peerId: String, body: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val sinceRaw = body["since"]
        if (sinceRaw != null && HiveJson.asMap(sinceRaw) == null) {
            throw HiveException("bad_request", "since 必须是对象")
        }
        val since = HiveJson.asMap(sinceRaw) ?: emptyMap()
        val stmtRaw = body["statements"]
        if (stmtRaw != null && HiveJson.asList(stmtRaw) == null) {
            throw HiveException("bad_request", "statements 必须是数组")
        }
        val list = HiveJson.asList(stmtRaw) ?: emptyList()
        if (list.size > 500) throw HiveException("bad_request", "单次 statements 过多")

        val now = clock()
        nodeTable?.recordPeerTraffic(peerId, now)
        val table = nodeTable
        if (table != null) {
            for (item in list) {
                val env = HiveJson.asMap(item) ?: continue
                if (env.containsKey("hops")) {
                    val h = HiveJson.asLong(env["hops"])
                    if (h == null || h < 0 || h > 2) continue
                }
                table.mergeEnvelope(env, directPeerId = peerId, now = now)
            }
        }
        HiveJson.asMap(body["seen"])?.let { observeSeen(peerId, it) }
        val outgoing = table?.outgoingForPeer(peerId, since, getOwnStatement(false), now) ?: ArrayList()
        val seen = table?.seenMap(ownCounter()) ?: linkedMapOf()
        return linkedMapOf(
            "statements" to outgoing,
            "seen" to seen
        )
    }

    // ---------------- bye / revoke / 同步 ----------------

    private fun handleBye(peerId: String) {
        nodeTable?.recordLinkDown(peerId, clock())
        val st = peerSync.getOrPut(peerId) { PeerSyncState() }
        runCatching { st.session?.close() }
        st.session = null
        st.nextAttemptAtMs = clock() + HiveProtocol.BYE_BACKOFF_MS
        st.backoffMs = HiveProtocol.BYE_BACKOFF_MS
        audit?.write("bye_received", linkedMapOf("peer_node_id" to peerId))
    }

    private fun handleRevokeReceived(
        peerId: String,
        body: Map<String, Any?>,
        currentSocket: SSLSocket
    ): LinkedHashMap<String, Any?> {
        val target = body["target_node_id"]
        if (target != null && target !is String) throw HiveException("bad_request", "target_node_id 不合法")
        val selfId = identity?.nodeId
        if (target != null && target != selfId && target != peerId) {
            throw HiveException("bad_request", "target_node_id 不匹配")
        }
        val ts = trustStore
        val rec = ts?.get(peerId)
        if (rec != null && rec["trust_status"] == "trusted") {
            ts.markRevoked(peerId, "peer_revoke", clock())
            audit?.write("revoke_received", linkedMapOf("peer_node_id" to peerId, "target_node_id" to target))
        } else {
            audit?.write("revoke_received_noop", linkedMapOf("peer_node_id" to peerId, "target_node_id" to target))
        }
        rebuildServerContext()
        registry.closePeer(peerId, exclude = currentSocket)
        val st = peerSync[peerId]
        if (st != null) {
            if (st.session != null && !st.session!!.isConnected) st.session = null
            st.nextAttemptAtMs = clock() + 30_000L
        }
        nodeTable?.recordLinkDown(peerId, clock())
        refreshUi()
        return linkedMapOf("ok" to true, "revoked" to peerId)
    }

    fun revokeTrust(nodeId: String) {
        scope.launch {
            try {
                val ts = trustStore ?: throw HiveException("unavailable", "蜂群身份尚未就绪")
                val rec = ts.get(nodeId) ?: throw HiveException("not_found", "信任记录不存在")
                if (rec["trust_status"] != "trusted") {
                    registry.closePeer(nodeId)
                    rebuildServerContext()
                    refreshUi(message = "该设备已撤销")
                    return@launch
                }
                // 1) 先尽力通知（用仍有效的信任记录）
                var notified = false
                try {
                    val host = rec["peer_address"] as? String
                    val port = HiveJson.asInt(rec["peer_port"])
                    if (!host.isNullOrBlank() && port != null) {
                        val client = HiveTlsClient(identity!!, rec, host, port, registry, log, clock)
                        try {
                            client.post(HiveProtocol.PATH_REVOKE, linkedMapOf("target_node_id" to nodeId), 2_000L)
                            notified = true
                        } finally {
                            runCatching { client.close() }
                        }
                    }
                } catch (e: Exception) {
                    log("撤销通知发送失败（不影响本地撤销，${e.javaClass.simpleName}）", null)
                }
                // 2) 本地 revoked + 审计
                ts.markRevoked(nodeId, "user_revoke", clock())
                audit?.write("revoke", linkedMapOf("peer_node_id" to nodeId, "notified" to notified))
                // 3) 立刻关闭与该 node_id 的所有活动连接（旧会话下一请求必失败）
                registry.closePeer(nodeId)
                peerSync.remove(nodeId)?.let { st -> runCatching { st.session?.close() }; st.session = null }
                // 4) 重建 TLS 信任表（新握手失败）
                rebuildServerContext()
                nodeTable?.recordLinkDown(nodeId, clock())
                val name = (rec["peer_name"] as? String)?.ifBlank { nodeId.take(8) } ?: nodeId.take(8)
                refreshUi(message = "已撤销对 $name 的信任")
            } catch (e: Exception) {
                log("撤销信任失败", e)
                refreshUi(error = "撤销失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun sendByeToAll(timeoutMs: Long) {
        val ts = trustStore ?: return
        val ident = identity ?: return
        for (rec in ts.listTrusted()) {
            val pid = rec["peer_node_id"] as? String ?: continue
            val st = peerSync[pid]
            val existing = st?.session?.takeIf { it.isConnected }
            if (existing != null) {
                runCatching { existing.post(HiveProtocol.PATH_BYE, linkedMapOf("reason" to "shutdown"), timeoutMs) }
                continue
            }
            val host = rec["peer_address"] as? String ?: continue
            val port = HiveJson.asInt(rec["peer_port"]) ?: continue
            val client = runCatching { HiveTlsClient(ident, rec, host, port, null, log, clock) }.getOrNull() ?: continue
            try {
                client.ensureConnected(timeoutMs)
                client.post(HiveProtocol.PATH_BYE, linkedMapOf("reason" to "shutdown"), timeoutMs)
            } catch (_: Exception) {
                // 尽力而为
            } finally {
                runCatching { client.close() }
            }
        }
    }

    private fun refreshPeerFromDiscovery(peerId: String): Boolean {
        val row = discovery?.getDiscovered(clock())?.firstOrNull { it.nodeId == peerId } ?: return false
        if (row.address.isBlank() || row.port !in 1..65535) return false
        trustStore?.updateHints(peerId, address = row.address, port = row.port)
        return true
    }

    // ---------------- 能力表版本合并（§5.1，后台异步 + 2/5/10/30s 退避） ----------------

    private fun scheduleCapsFailure(peerId: String, st: CapsFetchState, revision: Int, reason: String) {
        val delayMs = st.backoffMs.coerceIn(2_000L, 30_000L)
        st.nextAttemptAtMs = clock() + delayMs
        st.backoffMs = when {
            delayMs <= 2_000L -> 5_000L
            delayMs <= 5_000L -> 10_000L
            else -> 30_000L
        }
        log("[hive] 能力表取回失败（保留旧值，稍后重试）：${peerId.take(8)} rev=$revision ${reason.take(160)}", null)
        audit?.write(
            "caps_fetch_failed",
            linkedMapOf("peer_node_id" to peerId, "caps_revision" to revision, "reason" to reason.take(240))
        )
    }

    private fun runCapsFetch(peerId: String, target: HiveCapsSummary, st: CapsFetchState) {
        val revision = target.revision
        try {
            val ts = trustStore ?: return
            val ident = identity ?: return
            val table = nodeTable ?: return
            val rec = ts.get(peerId) ?: return
            if (rec["trust_status"] != "trusted") return
            var host = rec["peer_address"] as? String
            var port = HiveJson.asInt(rec["peer_port"])
            if (host.isNullOrBlank() || port == null || port !in 1..65535) {
                if (refreshPeerFromDiscovery(peerId)) {
                    val rec2 = ts.get(peerId)
                    host = rec2?.get("peer_address") as? String
                    port = HiveJson.asInt(rec2?.get("peer_port"))
                }
            }
            val endpointHost = host
            val endpointPort = port
            if (endpointHost.isNullOrBlank() || endpointPort == null || endpointPort !in 1..65535) {
                scheduleCapsFailure(peerId, st, revision, "no_endpoint")
                return
            }
            val fetched = try {
                val client = HiveTlsClient(
                    identity = ident,
                    trustRecord = rec,
                    host = endpointHost,
                    port = endpointPort,
                    registry = registry,
                    log = log,
                    clock = clock,
                    trustValidator = { ts.isTrusted(peerId) }
                )
                try {
                    val who = client.get(HiveProtocol.PATH_WHOAMI, HiveProtocol.NORMAL_TIMEOUT_MS)
                    if ((who["node_id"] as? String) != peerId) {
                        throw HiveException("forbidden", "identity_mismatch")
                    }
                    client.get(HiveProtocol.PATH_CAPS, HiveProtocol.NORMAL_TIMEOUT_MS)
                } finally {
                    runCatching { client.close() }
                }
            } catch (e: Exception) {
                scheduleCapsFailure(peerId, st, revision, e.message ?: e.javaClass.simpleName)
                return
            }
            val cur = table.pendingCaps(peerId)
            if (cur == null || cur != target) {
                // 取回期间声明已更新或已处理：丢弃旧结果，按新目标重取
                st.targetRevision = -1
                st.nextAttemptAtMs = 0L
                st.backoffMs = 2_000L
                return
            }
            val res = table.applyCaps(peerId, fetched, expected = target)
            st.nextAttemptAtMs = 0L
            st.backoffMs = 2_000L
            when (res.status) {
                "updated" -> {
                    // 日志由 HiveTable.applyCaps 通过 log 回调输出：[hive] caps 更新 <peer> rev=N
                    audit?.write(
                        "caps_updated",
                        linkedMapOf(
                            "peer_node_id" to peerId,
                            "caps_revision" to target.revision,
                            "caps_digest" to target.digest,
                            "caps_schema_version" to target.schemaVersion
                        )
                    )
                    refreshUi()
                }
                "conflict" -> {
                    log("[hive] 能力表冲突（不更新、保留旧值）：${peerId.take(8)} rev=${target.revision} checks=${res.checks}", null)
                    audit?.write(
                        "caps_conflict",
                        linkedMapOf(
                            "peer_node_id" to peerId,
                            "caps_revision" to target.revision,
                            "checks" to res.checks
                        )
                    )
                    refreshUi()
                }
                "stale" -> Unit
                else -> scheduleCapsFailure(peerId, st, revision, "apply=${res.status}")
            }
        } catch (e: Exception) {
            log("能力表取回异常", e)
            scheduleCapsFailure(peerId, st, revision, e.javaClass.simpleName)
        } finally {
            st.inFlight = false
        }
    }

    private fun scheduleSyncFailure(st: PeerSyncState) {
        val delayMs = st.backoffMs.coerceIn(1_000L, HiveProtocol.MAX_BACKOFF_MS)
        st.nextAttemptAtMs = clock() + delayMs
        st.backoffMs = (delayMs * 2).coerceAtMost(HiveProtocol.MAX_BACKOFF_MS)
    }

    private fun runPeerSync(peerId: String, st: PeerSyncState) {
        try {
            val ts = trustStore ?: return
            val ident = identity ?: return
            val table = nodeTable ?: return
            val rec = ts.get(peerId)
            if (rec == null || rec["trust_status"] != "trusted") {
                runCatching { st.session?.close() }
                st.session = null
                return
            }
            if (signingHalted) {
                st.nextAttemptAtMs = clock() + HiveProtocol.HEARTBEAT_INTERVAL_MS
                return
            }
            var host = rec["peer_address"] as? String
            var port = HiveJson.asInt(rec["peer_port"])
            var refreshed = false
            if (host.isNullOrBlank() || port == null || port !in 1..65535) {
                if (refreshPeerFromDiscovery(peerId)) {
                    val rec2 = ts.get(peerId)
                    host = rec2?.get("peer_address") as? String
                    port = HiveJson.asInt(rec2?.get("peer_port"))
                    refreshed = true
                }
            }
            if (host.isNullOrBlank() || port == null || port !in 1..65535) {
                scheduleSyncFailure(st)
                return
            }
            var currentRec: Map<String, Any?> = rec
            var attempt = 0
            while (attempt < 2) {
                attempt++
                try {
                    var client = st.session
                    if (client == null || !client.isConnected || client.remoteHost != host || client.remotePort != port) {
                        runCatching { client?.close() }
                        val newClient = HiveTlsClient(
                            identity = ident,
                            trustRecord = currentRec,
                            host = host ?: "",
                            port = port ?: 0,
                            registry = registry,
                            log = log,
                            clock = clock,
                            trustValidator = { ts.isTrusted(peerId) }
                        )
                        st.session = newClient
                        client = newClient
                    }
                    // 握手后应用层复核 whoami.node_id 必须与证书指纹对应的信任记录一致
                    val who = client.get(HiveProtocol.PATH_WHOAMI, HiveProtocol.NORMAL_TIMEOUT_MS)
                    if ((who["node_id"] as? String) != peerId) {
                        runCatching { client.close() }
                        st.session = null
                        audit?.write("identity_mismatch", linkedMapOf("peer_node_id" to peerId))
                        log("对端 whoami.node_id 与信任记录不一致，断开", null)
                        throw HiveException("forbidden", "identity_mismatch")
                    }
                    val sinceCopy = LinkedHashMap<String, Any?>()
                    synchronized(st) { for ((k, v) in st.since) sinceCopy[k] = v }
                    val outgoing = table.outgoingForPeer(peerId, sinceCopy, getOwnStatement(false), clock())
                    val resp = client.post(
                        HiveProtocol.PATH_TABLE_SYNC,
                        linkedMapOf("since" to sinceCopy, "statements" to outgoing),
                        HiveProtocol.TABLE_SYNC_TIMEOUT_MS
                    )
                    // 出站同步成功本身也是一次已认证流量；必须在 mergeEnvelope 把本邻居行置 up 之前记录，
                    // 否则会漏掉「非 up → up」的中继恢复重算。
                    table.recordPeerTraffic(peerId, clock(), host, port)
                    val seenAny = HiveJson.asMap(resp["seen"])
                    if (seenAny != null) {
                        observeSeen(peerId, seenAny)
                        synchronized(st) {
                            st.since.clear()
                            for ((k, v) in seenAny) {
                                val l = HiveJson.asLong(v)
                                if (l != null) st.since[k] = l
                            }
                        }
                    }
                    val statements = HiveJson.asList(resp["statements"]) ?: emptyList()
                    for (item in statements) {
                        val env = HiveJson.asMap(item) ?: continue
                        if (env.containsKey("hops")) {
                            val h = HiveJson.asLong(env["hops"])
                            if (h == null || h < 0 || h > 2) continue
                        }
                        table.mergeEnvelope(env, directPeerId = peerId, now = clock())
                    }
                    st.backoffMs = 1_000L
                    st.nextAttemptAtMs = clock() + HiveProtocol.HEARTBEAT_INTERVAL_MS
                    refreshUi()
                    return
                } catch (e: HiveException) {
                    if (e.status == 401 || e.status == 403) {
                        runCatching { st.session?.close() }
                        st.session = null
                        audit?.write("sync_forbidden", linkedMapOf("peer_node_id" to peerId, "status" to e.status))
                        scheduleSyncFailure(st)
                        return
                    }
                    runCatching { st.session?.close() }
                    st.session = null
                    if (attempt == 1 && !refreshed && refreshPeerFromDiscovery(peerId)) {
                        val rec2 = ts.get(peerId)
                        val h2 = rec2?.get("peer_address") as? String
                        val p2 = HiveJson.asInt(rec2?.get("peer_port"))
                        if (rec2 != null && !h2.isNullOrBlank() && p2 != null && p2 in 1..65535 && (h2 != host || p2 != port)) {
                            host = h2
                            port = p2
                            currentRec = rec2
                            refreshed = true
                            continue
                        }
                    }
                    scheduleSyncFailure(st)
                    return
                } catch (e: Exception) {
                    runCatching { st.session?.close() }
                    st.session = null
                    if (attempt == 1 && !refreshed && refreshPeerFromDiscovery(peerId)) {
                        val rec2 = ts.get(peerId)
                        val h2 = rec2?.get("peer_address") as? String
                        val p2 = HiveJson.asInt(rec2?.get("peer_port"))
                        if (rec2 != null && !h2.isNullOrBlank() && p2 != null && p2 in 1..65535 && (h2 != host || p2 != port)) {
                            host = h2
                            port = p2
                            currentRec = rec2
                            refreshed = true
                            continue
                        }
                    }
                    scheduleSyncFailure(st)
                    return
                }
            }
        } catch (e: Exception) {
            log("同步线程异常", e)
        } finally {
            st.syncing = false
        }
    }
    // ---------------- 发现广播 / 配对操作 ----------------

    private fun buildAnnounceFields(): Map<String, Any?> {
        val ident = identity ?: return emptyMap()
        val pp = pairing?.currentPairPort()?.takeIf { pairing?.windowOpen(clock()) == true }
        val fields = linkedMapOf<String, Any?>(
            "node_id" to ident.nodeId,
            "boot_id" to ident.bootId,
            "name" to ident.name,
            "port" to mainPort,
            "pairing" to (pp != null),
            "caps_schema_version" to (HiveJson.asInt(caps["caps_schema_version"]) ?: HiveCaps.CAPS_SCHEMA_VERSION),
            "caps_revision" to capsRevision,
            "caps_digest" to capsDigest,
            "ts" to clock()
        )
        if (pp != null) fields["pair_port"] = pp
        return fields
    }

    fun openPairWindow() {
        scope.launch {
            try {
                if (!_enabled) throw HiveException("unavailable", "请先开启蜂群")
                if (app.powerGuard.isPaused()) throw HiveException("unavailable", "电量守护暂停中，不能开启配对")
                val ident = identity ?: throw HiveException("unavailable", "蜂群身份尚未就绪")
                val pm = pairing ?: throw HiveException("unavailable", "蜂群配对服务尚未就绪")
                closePairWindowInternal(announce = false)
                pm.openWindow(120)
                val srv = HivePairServer(ident, pm, log)
                if (!srv.start()) {
                    pm.closeWindow()
                    throw HiveException("unavailable", "配对端口启动失败")
                }
                pairServer = srv
                pm.setPairPort(srv.port)
                discovery?.announceNow()
                lastError = null
                postMessage("配对窗口已打开（120 秒）")
                refreshUi()
            } catch (e: Exception) {
                clearMessage()
                lastError = "打开配对窗口失败：${e.message ?: e.javaClass.simpleName}"
                refreshUi()
            }
        }
    }

    fun closePairWindow() {
        scope.launch {
            closePairWindowInternal(announce = true)
            postMessage("配对窗口已关闭")
            refreshUi()
        }
    }

    private fun closePairWindowInternal(announce: Boolean) {
        runCatching { pairServer?.stop() }
        pairServer = null
        runCatching { pairing?.closeWindow() }
        if (announce) discovery?.announceNow()
    }

    /** B 侧 UI 点「确认」。 */
    fun confirmPair(pairId: String) {
        try {
            pairing?.confirmPending(pairId)
            lastError = null
            postMessage("已确认，等待对方提交签名")
            refreshUi()
        } catch (e: HiveException) {
            lastError = "确认失败：${e.message}"
            refreshUi()
        }
    }

    /** B 侧 UI 点「拒绝」。 */
    fun denyPair(pairId: String) {
        pairing?.denyPending(pairId)
        lastError = null
        postMessage("已拒绝配对")
        refreshUi()
    }

    /** A 侧发起配对：从发现列表或手输地址 + 6 位码。 */
    fun pairStart(discoveredNodeId: String?, manualAddress: String, code: String) {
        scope.launch {
            try {
                if (!_enabled) throw HiveException("unavailable", "请先开启蜂群")
                if (app.powerGuard.isPaused()) throw HiveException("unavailable", "电量守护暂停中，不能发起配对")
                val ident = identity ?: throw HiveException("unavailable", "蜂群身份尚未就绪")
                val pm = pairing ?: throw HiveException("unavailable", "蜂群配对服务尚未就绪")
                val cleanCode = code.trim()
                if (!HiveCrypto.isPairCode6(cleanCode)) throw HiveException("bad_request", "配对码必须是 6 位数字")
                val (host, port) = resolvePairEndpoint(discoveredNodeId, manualAddress)
                val nonceA = HiveCrypto.randomNonceHex32()
                val payload = linkedMapOf<String, Any?>(
                    "code" to cleanCode,
                    "proto" to HiveCrypto.PROTO,
                    "node_id" to ident.nodeId,
                    "name" to ident.name,
                    "identity_public_key" to ident.identityPublicKeyB64,
                    "key_fingerprint" to ident.keyFingerprint,
                    "key_version" to ident.keyVersion,
                    "nonce_a" to nonceA,
                    "identity_certificate" to ident.certPem,
                    "main_port" to mainPort
                )
                val res = HivePairClient.request(
                    host = host,
                    port = port,
                    path = HiveProtocol.PATH_PAIR_BEGIN,
                    payload = payload,
                    expectedFingerprint = null,
                    timeoutMs = HiveProtocol.PAIR_BEGIN_ACCEPT_TIMEOUT_MS
                )
                val peerMap = HiveJson.asMap(res.body["peer"])
                val bNodeId = peerMap?.get("node_id") as? String
                val fallbackMainPort = bNodeId?.let { nid ->
                    discovery?.getDiscovered(clock())?.firstOrNull { it.nodeId == nid }?.port
                }
                pm.acceptBeginResponse(
                    body = res.body,
                    host = host,
                    pairPort = port,
                    tlsFingerprint = res.tlsFingerprint,
                    tlsCertPem = res.tlsCertPem,
                    nonceA = nonceA,
                    fallbackMainPort = fallbackMainPort,
                    now = clock()
                )
                lastError = null
                postMessage("已连接配对窗口，请核对校验码并点确认")
                refreshUi()
            } catch (e: HiveException) {
                clearMessage()
                lastError = "发起配对失败：${e.message}"
                refreshUi()
            } catch (e: Exception) {
                log("发起配对异常", e)
                clearMessage()
                lastError = "发起配对失败：${e.javaClass.simpleName}"
                refreshUi()
            }
        }
    }

    private fun resolvePairEndpoint(discoveredNodeId: String?, manualAddress: String): Pair<String, Int> {
        val discovered = discovery?.getDiscovered(clock()) ?: emptyList()
        if (!discoveredNodeId.isNullOrBlank()) {
            val row = discovered.firstOrNull { it.nodeId == discoveredNodeId && it.pairing && it.pairPort != null }
                ?: throw HiveException("bad_request", "该设备当前未打开配对窗口")
            return row.address to row.pairPort!!
        }
        var raw = manualAddress.trim()
        if (raw.isEmpty()) throw HiveException("bad_request", "请输入 地址:配对端口")
        if (raw.startsWith("hive-pair://")) {
            raw = "https://" + raw.removePrefix("hive-pair://").substringBefore('/')
        }
        var host: String
        var port: Int? = null
        when {
            raw.startsWith("http://") || raw.startsWith("https://") -> {
                val hostPort = raw.substringAfter("://").substringBefore('/')
                if (hostPort.contains(':')) {
                    host = hostPort.substringBeforeLast(':')
                    port = hostPort.substringAfterLast(':').toIntOrNull()
                        ?: throw HiveException("bad_request", "配对端口不合法")
                } else {
                    host = hostPort
                }
            }
            raw.count { it == ':' } == 1 && raw.substringAfterLast(':').isNotEmpty() &&
                raw.substringAfterLast(':').all { it.isDigit() } -> {
                host = raw.substringBeforeLast(':')
                port = raw.substringAfterLast(':').toIntOrNull()
                    ?: throw HiveException("bad_request", "配对端口不合法")
            }
            else -> host = raw
        }
        if (host.isBlank()) throw HiveException("bad_request", "地址不合法")
        val aliasHosts = if (host.equals("localhost", ignoreCase = true)) setOf(host, "127.0.0.1") else setOf(host)
        val rows = discovered.filter { it.address in aliasHosts && it.pairing && it.pairPort != null }
        if (port == null) {
            if (rows.isEmpty()) throw HiveException("bad_request", "未发现该地址的配对窗口，请填写 IP:配对端口")
            if (rows.size > 1) throw HiveException("bad_request", "该地址有多个配对窗口，请填写 IP:配对端口")
            port = rows[0].pairPort
        } else {
            for (r in rows) {
                if (r.port == port) {
                    port = r.pairPort
                    break
                }
            }
        }
        val finalPort = port ?: throw HiveException("bad_request", "配对端口不合法")
        if (finalPort !in 1..65535) throw HiveException("bad_request", "配对端口不合法")
        return host to finalPort
    }

    /** A 侧 UI 点「确认」：发 sig_a；409 时每 0.5 秒重试到过期；收 sig_b 验签后才写信任。 */
    fun confirmOutgoing(pairId: String) {
        scope.launch { confirmOutgoingInternal(pairId) }
    }

    private suspend fun confirmOutgoingInternal(pairId: String) {
        if (!activePairRetries.add(pairId)) return
        try {
            confirmOutgoingInner(pairId)
        } finally {
            activePairRetries.remove(pairId)
        }
    }

    private suspend fun confirmOutgoingInner(pairId: String) {
        val pm = pairing ?: return
        val info = pm.outgoingInfo(pairId) ?: run {
            lastError = "配对请求不存在"
            refreshUi()
            return
        }
        val stateNow = info["state"] as? String ?: ""
        if (stateNow == "trusted") return
        if (stateNow != "awaiting_confirm" && stateNow != "waiting_peer_confirm") {
            refreshUi()
            return
        }
        val sigA = try {
            pm.confirmOutgoing(pairId)
        } catch (e: HiveException) {
            lastError = "确认配对失败：${e.message}"
            refreshUi()
            return
        }
        val host = info["host"] as? String ?: return
        val port = HiveJson.asInt(info["pair_port"]) ?: return
        val expectedFp = info["key_fingerprint"] as? String ?: return
        val expiresAt = HiveJson.asLong(info["expires_at"]) ?: clock()
        val peerName = info["peer_name"] as? String ?: "对端"

        while (_enabled && clock() < expiresAt) {
            val curState = pm.outgoingState(pairId)
            if (curState == "trusted" || curState == "cancelled" || curState == "failed" || curState == "expired") break
            try {
                val res = HivePairClient.request(
                    host = host,
                    port = port,
                    path = HiveProtocol.PATH_PAIR_ACCEPT,
                    payload = linkedMapOf("pair_id" to pairId, "sig_a" to sigA, "confirmed" to true),
                    expectedFingerprint = expectedFp,
                    timeoutMs = HiveProtocol.PAIR_BEGIN_ACCEPT_TIMEOUT_MS
                )
                val accepted = res.body["accepted"] == true
                val sigB = res.body["sig_b"] as? String
                if (!accepted || sigB == null) {
                    pm.markOutgoingFailure(pairId, 403, "被配对端未接受确认")
                    clearMessage()
                    lastError = "配对失败：被配对端未接受确认"
                    refreshUi()
                    return
                }
                pm.completeOutgoing(pairId, sigB, clock())
                lastError = null
                postMessage("配对成功：已信任 $peerName")
                refreshUi()
                return
            } catch (e: HiveException) {
                when (e.status) {
                    409 -> {
                        pm.markOutgoingWaitingPeer(pairId, clock())
                        lastError = null
                        postMessage("等待对方确认（每 0.5 秒重试）")
                        refreshUi()
                        delay(500)
                    }
                    410 -> {
                        pm.markOutgoingFailure(pairId, 410, e.message ?: e.code)
                        clearMessage()
                        lastError = "配对已过期"
                        refreshUi()
                        return
                    }
                    400, 403, 404 -> {
                        pm.markOutgoingFailure(pairId, e.status, e.message ?: e.code)
                        clearMessage()
                        lastError = "配对失败：${e.message}"
                        refreshUi()
                        return
                    }
                    else -> {
                        postMessage("等待对方确认（${e.message ?: "暂时无法连接"}）")
                        refreshUi()
                        delay(500)
                    }
                }
            } catch (e: Exception) {
                postMessage("等待对方确认（${e.javaClass.simpleName}）")
                refreshUi()
                delay(500)
            }
        }
        if (pm.outgoingState(pairId) != "trusted") {
            pm.markOutgoingFailure(pairId, 410, "配对已过期")
            clearMessage()
            lastError = "配对已过期"
            refreshUi()
        }
    }

    fun denyOutgoing(pairId: String) {
        scope.launch {
            val info = pairing?.outgoingInfo(pairId)
            if (info != null) {
                val host = info["host"] as? String
                val port = HiveJson.asInt(info["pair_port"])
                val expectedFp = info["key_fingerprint"] as? String
                if (!host.isNullOrBlank() && port != null) {
                    runCatching {
                        HivePairClient.request(
                            host = host,
                            port = port,
                            path = HiveProtocol.PATH_PAIR_CANCEL,
                            payload = linkedMapOf("pair_id" to pairId),
                            expectedFingerprint = expectedFp,
                            timeoutMs = HiveProtocol.PAIR_CANCEL_TIMEOUT_MS
                        )
                    }
                }
                pairing?.cancelOutgoing(pairId)
            }
            lastError = null
            postMessage("已取消配对")
            refreshUi()
        }
    }

    // ---------------- 名字 / 重置身份 ----------------

    fun setIdentityName(newName: String) {
        scope.launch {
            try {
                val clean = newName.trim().take(32)
                if (clean.isBlank()) throw HiveException("bad_request", "名字不能为空")
                val cur = identity
                if (cur != null) {
                    if (clean == cur.name) return@launch
                    val renamed = HiveIdentityManager.rename(dataDir, cur, clean, log)
                    identity = renamed
                    getOwnStatement(false) // 名字变化 → 新声明（counter +1）
                    triggerSyncAll()
                } else {
                    // 蜂群关闭时也允许改磁盘身份名（只改 identity.json 的公开 name 字段）
                    val meta = HiveIdentityManager.peekPublic(dataDir)
                        ?: throw HiveException("unavailable", "身份尚未初始化")
                    if (clean == meta.name) return@launch
                    HiveIdentityManager.renameStored(dataDir, clean)
                        ?: throw HiveException("unavailable", "身份文件不可写")
                }
                lastError = null
                postMessage("名字已更新")
                refreshUi()
            } catch (e: Exception) {
                lastError = "改名失败：${e.message ?: e.javaClass.simpleName}"
                refreshUi()
            }
        }
    }

    fun resetIdentity() {
        busyFlag = true
        postMessage("正在重置本机身份…")
        refreshUi()
        scope.launch {
            val wasEnabled = _enabled
            try {
                val oldShort = (identity?.nodeId ?: HiveIdentityManager.peekPublic(dataDir)?.nodeId)
                    ?.takeLast(4).orEmpty()
                runCatching { sendByeToAll(1200L) }
                cleanupNetwork()
                _enabled = false
                starting = false

                HiveIdentityManager.deleteIdentityFiles(appContext, dataDir)
                for (name in listOf("counter.json", "counter.json.bak", "caps_state.json", "port.json", "nodes.json")) {
                    runCatching { File(dataDir, name).delete() }
                }
                val trustDir = File(dataDir, "trust")
                trustDir.listFiles()?.forEach { runCatching { it.delete() } }
                // S3：明确记为 old_node_short（被重置掉的旧身份后 4 位），不再与「新身份短码」混淆
                val au = audit ?: runCatching { AuditLog(dataDir) }.getOrNull()
                if (au != null) {
                    audit = au
                    if (oldShort.isNotEmpty()) {
                        au.write("identity_reset", linkedMapOf("old_node_short" to oldShort))
                    }
                }

                identity = null
                trustStore = null
                counterStore = null
                nodeTable = null
                pairing = null
                discovery = null
                ops = null
                capsDetail = null
                accessLog = emptyList()
                caps = LinkedHashMap()
                capsRevision = 0
                capsDigest = ""
                mainPort = 0
                ownStatement = null
                signingHalted = false
                lastNodeStatus = ""
                statusSince = 0L
                peerSync.clear()
                capsFetch.clear()

                if (wasEnabled) {
                    starting = true
                    startInternal()
                    postMessage("已重置本机身份")
                    lastError = null
                    refreshUi()
                } else {
                    identity = HiveIdentityManager.loadOrCreate(appContext, dataDir, null, log)
                    audit = AuditLog(dataDir)
                    busyFlag = false
                    lastError = null
                    postMessage("已重置本机身份")
                    refreshUi()
                }
            } catch (e: Exception) {
                log("重置身份失败", e)
                busyFlag = false
                starting = false
                _enabled = false
                _wantedEnabled = false
                clearMessage()
                lastError = "重置身份失败：${e.message ?: e.javaClass.simpleName}"
                refreshUi()
            }
        }
    }
    // ---------------- 跨设备可见性（v2.7）：授权 / 能力详情 / 访问记录 ----------------

    /** 更新某台已信任设备的 ops 授权（仅 HiveOpsProtocol.SUPPORTED_OPS 白名单；持久化 + 审计 + 刷新 UI）。 */
    fun setAllowedOps(nodeId: String, ops: List<String>) {
        opsAuthExecutor.execute {
            try {
                if (!_enabled) {
                    refreshUi(error = "先开启蜂群")
                    return@execute
                }
                val ts = trustStore ?: throw HiveException("unavailable", "蜂群身份尚未就绪")
                val rec = ts.get(nodeId) ?: throw HiveException("not_found", "信任记录不存在")
                if (rec["trust_status"] != "trusted") throw HiveException("forbidden", "该设备未信任或已撤销")
                val before = ts.getAllowedOps(nodeId)
                if (!ts.setAllowedOps(nodeId, ops)) {
                    throw HiveException(
                        "bad_request",
                        "授权保存失败（仅允许 ${HiveOpsProtocol.SUPPORTED_OPS.joinToString(" / ")}）"
                    )
                }
                val after = ts.getAllowedOps(nodeId)
                audit?.write(
                    "allowed_ops_changed",
                    linkedMapOf("peer_node_id" to nodeId, "before" to before, "after" to after)
                )
                val label = if (after.isEmpty()) "全部关闭" else after.joinToString("、")
                refreshUi(message = "已更新设备授权：$label")
            } catch (e: Exception) {
                log("更新设备授权失败", e)
                refreshUi(error = "授权失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** 点已信任直连节点行：打开能力详情（先占位加载中，再 mTLS 实时取 GET /hive/v0/caps 并核对）。 */
    fun showCapsDetail(nodeId: String) {
        val seq = synchronized(lifecycleLock) { ++capsDetailSeq }
        val base = baseCapsDetail(nodeId)
        val ts = trustStore
        val rec = ts?.get(nodeId)
        if (rec == null || rec["trust_status"] != "trusted") {
            capsDetail = base.copy(
                error = "经中继看到/未信任，不能直接取能力详情",
                checkText = "未信任"
            )
            refreshUi()
            return
        }
        if (!_enabled) {
            capsDetail = base.copy(
                loading = false,
                error = "取不到（离线/校验不过）",
                note = "请先开启蜂群",
                checkText = "取不到实时能力表，暂无法核对"
            )
            refreshUi()
            return
        }
        val row = nodeTable?.effectiveRows(clock())?.firstOrNull { it["node_id"] == nodeId }
        val sourceKind = row?.let { HiveJson.asMap(it["source"])?.get("kind") as? String }
        if (sourceKind != null && sourceKind != "direct") {
            capsDetail = base.copy(
                error = "经中继看到/未信任，不能直接取能力详情",
                checkText = "经中继看到，不能直接取能力详情"
            )
            refreshUi()
            return
        }
        capsDetail = base.copy(loading = true, checkText = "加载中…")
        refreshUi()
        scope.launch {
            val result = try {
                fetchCapsDetail(nodeId, base)
            } catch (e: Exception) {
                base.copy(
                    loading = false,
                    error = "取不到（离线/校验不过）",
                    note = e.message ?: e.javaClass.simpleName,
                    checkText = "取不到实时能力表，暂无法核对",
                    fetchedAt = clock()
                )
            }
            if (synchronized(lifecycleLock) { capsDetailSeq } == seq) {
                capsDetail = result
                refreshUi()
            }
        }
    }

    fun clearCapsDetail() {
        synchronized(lifecycleLock) { capsDetailSeq++ }
        capsDetail = null
        refreshUi()
    }

    /** 读取审计 tail 最近 20 条 ops 访问记录（新的在前）并刷新 UI。 */
    fun loadOpsAccessLog() {
        scope.launch {
            val au = audit ?: runCatching { AuditLog(dataDir) }.getOrNull()
            val ts = trustStore
            val rows = ArrayList<HiveOpsAccessUi>()
            if (au != null) {
                for (m in runCatching { au.tail(200) }.getOrDefault(emptyList())) {
                    if (m["event"] != "ops") continue
                    val pid = (m["peer_node_id"] as? String) ?: ""
                    val name = (ts?.get(pid)?.get("peer_name") as? String)?.takeIf { it.isNotBlank() }
                        ?: pid.take(8)
                    val opRaw = (m["op"] as? String) ?: ""
                    val opLabel = when (opRaw) {
                        HiveOpsProtocol.OP_EVENTS_FILE -> "取原文件（events.file）"
                        HiveOpsProtocol.OP_MIC_CHUNK -> "听手机麦克风（mic.chunk）"
                        HiveOpsProtocol.OP_CAMERA_SNAPSHOT -> "看手机摄像头（camera.snapshot）"
                        HiveOpsProtocol.OP_SCREEN_SHOW -> "手机提示屏（screen.show）"
                        else -> opRaw
                    }
                    rows.add(
                        HiveOpsAccessUi(
                            ts = HiveJson.asLong(m["ts"]) ?: 0L,
                            peerNodeId = pid,
                            peerName = name,
                            op = opLabel,
                            ok = m["ok"] == true,
                            error = m["error"] as? String
                        )
                    )
                }
            }
            accessLog = rows.takeLast(20).reversed()
            refreshUi()
        }
    }
    private fun baseCapsDetail(nodeId: String): HiveCapsDetailUi {
        val now = clock()
        val row = nodeTable?.effectiveRows(now)?.firstOrNull { it["node_id"] == nodeId }
        val rec = trustStore?.get(nodeId)
        val fp = (rec?.get("key_fingerprint") as? String)
            ?: (row?.get("key_fingerprint") as? String) ?: ""
        val name = (row?.get("name") as? String)?.takeIf { it.isNotBlank() }
            ?: (rec?.get("peer_name") as? String)?.takeIf { it.isNotBlank() }
            ?: nodeId.take(8)
        val declared = nodeTable?.declaredCapsOf(nodeId)
        val fallbackRev = HiveJson.asInt(row?.get("caps_revision")) ?: declared?.revision
        return HiveCapsDetailUi(
            nodeId = nodeId,
            name = name,
            shortFingerprint = HiveCrypto.displayFingerprint(fp),
            ownStatus = (row?.get("node_status") as? String) ?: "unknown",
            linkStatus = (row?.get("link_status") as? String) ?: "unknown",
            sessionStatus = (row?.get("session_status") as? String) ?: "none",
            capsRevision = fallbackRev,
            capsSchemaVersion = HiveJson.asInt(row?.get("caps_schema_version")) ?: declared?.schemaVersion,
            declaredAvailable = declared != null,
            declaredRevision = declared?.revision,
            declaredDigest = declared?.digest,
            checkResult = if (declared == null) "no_declaration" else "unverified",
            checkText = if (declared == null) "尚未收到签名声明，暂无法核对" else "尚未实时核对"
        )
    }

    private fun fetchCapsDetail(nodeId: String, base: HiveCapsDetailUi): HiveCapsDetailUi {
        fun offline(note: String) = base.copy(
            loading = false,
            error = "取不到（离线/校验不过）",
            note = note,
            checkText = "取不到实时能力表，暂无法核对",
            fetchedAt = clock()
        )
        val ts = trustStore ?: return offline("蜂群尚未就绪")
        val ident = identity ?: return offline("蜂群身份尚未就绪")
        val rec0 = ts.get(nodeId) ?: return offline("信任记录不存在")
        if (rec0["trust_status"] != "trusted") {
            return base.copy(
                loading = false,
                error = "经中继看到/未信任，不能直接取能力详情",
                checkText = "未信任"
            )
        }
        var host = rec0["peer_address"] as? String
        var port = HiveJson.asInt(rec0["peer_port"])
        if (host.isNullOrBlank() || port == null || port !in 1..65535) {
            if (refreshPeerFromDiscovery(nodeId)) {
                val rec2 = ts.get(nodeId)
                host = rec2?.get("peer_address") as? String
                port = HiveJson.asInt(rec2?.get("peer_port"))
            }
        }
        val endpointHost = host
        val endpointPort = port
        if (endpointHost.isNullOrBlank() || endpointPort == null || endpointPort !in 1..65535) {
            return offline("没有可用的地址/端口")
        }
        val rec = ts.get(nodeId) ?: rec0
        val fetched = try {
            val client = HiveTlsClient(
                identity = ident,
                trustRecord = rec,
                host = endpointHost,
                port = endpointPort,
                registry = registry,
                log = log,
                clock = clock,
                trustValidator = { ts.isTrusted(nodeId) }
            )
            try {
                val who = client.get(HiveProtocol.PATH_WHOAMI, HiveProtocol.NORMAL_TIMEOUT_MS)
                if ((who["node_id"] as? String) != nodeId) {
                    throw HiveException("forbidden", "identity_mismatch")
                }
                client.get(HiveProtocol.PATH_CAPS, HiveProtocol.NORMAL_TIMEOUT_MS)
            } finally {
                runCatching { client.close() }
            }
        } catch (e: Exception) {
            return offline("对方不在线或没响应：${e.message ?: e.javaClass.simpleName}")
        }
        val declared = nodeTable?.declaredCapsOf(nodeId)
        val selfOk = runCatching { HiveCaps.verifyCapsDigest(fetched) }.getOrDefault(false)
        val checks: Map<String, Boolean>
        val checkResult: String
        val checkText: String
        if (declared == null) {
            checks = linkedMapOf("digest_self_consistent" to selfOk)
            checkResult = "no_declaration"
            checkText = "尚未收到签名声明，暂无法核对（摘要自洽 ${if (selfOk) "通过" else "不通过"}）"
        } else {
            val (ok, cks) = HiveCaps.validateRemoteCaps(
                fetched, declared.revision, declared.digest, declared.schemaVersion
            )
            checks = cks
            checkResult = if (ok) "pass" else "mismatch"
            checkText = if (ok) "通过" else "不一致"
        }
        val rev = HiveJson.asInt(fetched["caps_revision"]) ?: declared?.revision ?: base.capsRevision
        val schema = HiveJson.asInt(fetched["caps_schema_version"]) ?: declared?.schemaVersion ?: base.capsSchemaVersion
        val error = if (!selfOk) "取不到（离线/校验不过）" else null
        val note = when {
            !selfOk -> "摘要自洽校验不通过"
            checkResult == "mismatch" -> "摘要 / revision / schema 与已收到签名声明不一致"
            else -> null
        }
        return base.copy(
            capsRevision = rev,
            capsSchemaVersion = schema,
            declaredAvailable = declared != null,
            declaredRevision = declared?.revision ?: base.declaredRevision,
            declaredDigest = declared?.digest ?: base.declaredDigest,
            checkResult = checkResult,
            checkText = checkText,
            checks = checks,
            services = parseCapsServices(fetched),
            limits = parseCapsLimits(fetched),
            loading = false,
            error = error,
            note = note,
            fetchedAt = clock()
        )
    }
    private fun parseCapsServices(fetched: Map<String, Any?>): List<HiveCapsServiceUi> {
        val map = HiveJson.asMap(fetched["services"]) ?: return emptyList()
        val out = ArrayList<HiveCapsServiceUi>()
        val detailKeys = listOf(
            "model", "can_stream", "max_streams", "rate", "channels",
            "max_seconds", "dim", "builtin", "notifications", "read_only"
        )
        for ((name, v) in map) {
            val m = HiveJson.asMap(v) ?: continue
            val state = (m["state"] as? String) ?: "unknown"
            val reason = m["reason"] as? String
            val parts = ArrayList<String>()
            for (k in detailKeys) {
                if (m.containsKey(k)) parts.add(k + "=" + m[k])
            }
            out.add(
                HiveCapsServiceUi(
                    name = name,
                    state = state,
                    reason = reason,
                    detail = parts.joinToString(" · ").takeIf { it.isNotBlank() }
                )
            )
        }
        return out
    }

    private fun parseCapsLimits(fetched: Map<String, Any?>): List<HiveCapsLimitUi> {
        val map = HiveJson.asMap(fetched["limits"]) ?: return emptyList()
        val out = ArrayList<HiveCapsLimitUi>()
        for ((k, v) in map) out.add(HiveCapsLimitUi(k, v?.toString() ?: ""))
        return out
    }
    /** 直接读 filesDir/events.json（容错；供 /ops 请求线程与缩略图回调调用，不碰主线程）。 */
    private fun readEventRecords(): List<LinkedHashMap<String, Any?>> {
        val file = File(appContext.filesDir, "events.json")
        val text = runCatching { if (file.isFile) file.readText(Charsets.UTF_8) else null }.getOrNull()
        if (text.isNullOrBlank()) return emptyList()
        val arr = HiveJson.asList(runCatching { HiveJson.parse(text) }.getOrNull()) ?: return emptyList()
        val out = ArrayList<LinkedHashMap<String, Any?>>(arr.size)
        for (item in arr) {
            val m = HiveJson.asMap(item) ?: continue
            val copy = LinkedHashMap<String, Any?>()
            copy.putAll(m)
            out.add(copy)
        }
        return out
    }

    private fun loadEventViews(): List<EventView> = readEventRecords().mapNotNull { m ->
        val id = m["id"] as? String ?: return@mapNotNull null
        EventView(
            id = id,
            createdAtMs = HiveJson.asLong(m["createdAtMs"]) ?: 0L,
            durationMs = HiveJson.asLong(m["durationMs"]) ?: 0L,
            sizeBytes = HiveJson.asLong(m["sizeBytes"]) ?: 0L,
            trigger = (m["trigger"] as? String) ?: "",
            videoWidth = HiveJson.asInt(m["videoWidth"]) ?: 0,
            videoHeight = HiveJson.asInt(m["videoHeight"]) ?: 0,
            faceCount = HiveJson.asInt(m["faceCount"]),
            faceName = m["faceName"] as? String,
            speakerName = m["speakerName"] as? String,
            personCount = HiveJson.asInt(m["personCount"]),
            aiLabel = m["aiLabel"] as? String
        )
    }

    /** 缩略图回调：只对视频（videoWidth>0 && videoHeight>0）返回 JPEG；音频/未知/失败一律 null → 404。 */
    private fun renderOpsThumb(id: String): ByteArray? {
        val m = readEventRecords().firstOrNull { (it["id"] as? String) == id } ?: return null
        val w = HiveJson.asInt(m["videoWidth"]) ?: 0
        val h = HiveJson.asInt(m["videoHeight"]) ?: 0
        if (w <= 0 || h <= 0) return null
        val uri = (m["uri"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val fileName = (m["fileName"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        return HiveThumbs.renderThumb(appContext, uri, fileName)
    }

    /**
     * events.file 元信息：事件记录 → content:// uri → 大小（storage.sizeOf 主 → resolver 查询次 →
     * openAssetFileDescriptor.length（>0 才用）再次 → record.sizeBytes 兜底）→ Content-Type
     * （宽高 video / 否则 audio；fileName 以 .mp4 结尾且宽高为 0 时按 video 兜底）。
     * 无记录/无 uri/size<=0 → null（由 HiveOps 映射 404）。
     */
    private fun resolveOpsFileInfo(id: String): FileInfo? {
        val m = readEventRecords().firstOrNull { (it["id"] as? String) == id } ?: return null
        val uriText = (m["uri"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val uri = runCatching { Uri.parse(uriText) }.getOrNull() ?: return null
        var size = runCatching {
            (appContext as? MuApplication)?.storage?.sizeOf(uri) ?: 0L
        }.getOrDefault(0L)
        if (size <= 0L) size = queryResolverSize(uri)
        if (size <= 0L) {
            val fdLen = runCatching {
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
            }.getOrDefault(0L)
            if (fdLen > 0L) size = fdLen
        }
        if (size <= 0L) size = HiveJson.asLong(m["sizeBytes"]) ?: 0L
        if (size <= 0L) return null
        val w = HiveJson.asInt(m["videoWidth"]) ?: 0
        val h = HiveJson.asInt(m["videoHeight"]) ?: 0
        val fileName = (m["fileName"] as? String) ?: ""
        val contentType = when {
            w > 0 && h > 0 -> HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO
            fileName.endsWith(".mp4", ignoreCase = true) -> HiveOpsProtocol.FILE_CONTENT_TYPE_VIDEO
            else -> HiveOpsProtocol.FILE_CONTENT_TYPE_AUDIO
        }
        return FileInfo(size = size, contentType = contentType)
    }

    private fun queryResolverSize(uri: Uri): Long = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !c.isNull(idx)) c.getLong(idx) else 0L
            } else {
                0L
            }
        } ?: 0L
    }.getOrDefault(0L)

    /**
     * 按 [offset, offset+length) 读取事件原文件分块（不整文件进内存；循环 skip + read 丢弃定位 offset）。
     * 只走 ContentResolver.openInputStream(content://…)；异常/空/读不到 → null（由 HiveOps 映射 500）。
     */
    private fun readOpsFile(id: String, offset: Long, length: Int): ByteArray? {
        if (offset < 0L || length <= 0) return null
        val m = readEventRecords().firstOrNull { (it["id"] as? String) == id } ?: return null
        val uriText = (m["uri"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val uri = runCatching { Uri.parse(uriText) }.getOrNull() ?: return null
        return try {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                var remaining = offset
                val discard = ByteArray(8192)
                while (remaining > 0L) {
                    val skipped = input.skip(remaining)
                    if (skipped > 0L) {
                        remaining -= skipped
                        continue
                    }
                    val want = minOf(remaining, discard.size.toLong()).toInt()
                    val n = input.read(discard, 0, want)
                    if (n < 0) return@use null
                    if (n > 0) remaining -= n
                }
                val out = ByteArray(length)
                var filled = 0
                while (filled < length) {
                    val n = input.read(out, filled, length - filled)
                    if (n < 0) break
                    if (n > 0) filled += n
                }
                when {
                    filled <= 0 -> null
                    filled == out.size -> out
                    else -> out.copyOf(filled)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }
    private fun refreshUi(message: String? = null, error: String? = null) {
        if (message != null) { postMessage(message); lastError = null }
        if (error != null) { lastError = error }
        try {
            val now = clock()
            if (lastMessage != null && lastMessageExpiresAtMs > 0L && now >= lastMessageExpiresAtMs) {
                synchronized(messageLock) {
                    if (lastMessage != null && lastMessageExpiresAtMs > 0L && now >= lastMessageExpiresAtMs) {
                        messageSeq++
                        lastMessage = null
                        lastMessageExpiresAtMs = 0L
                    }
                }
            }
            val ident = identity
            val idUi = ident?.let {
                HiveIdentityUi(
                    it.nodeId, it.bootId, it.name, it.keyVersion, it.keyFingerprint,
                    it.identityPublicKeyB64, it.keyStorage, it.createdAt, it.legacyId
                )
            } ?: HiveIdentityManager.peekPublic(dataDir)?.let { meta ->
                // S2：蜂群关闭（含冷启动）时从磁盘 identity.json 显示已有身份
                HiveIdentityUi(
                    nodeId = meta.nodeId,
                    bootId = "",
                    name = meta.name,
                    keyVersion = meta.keyVersion,
                    keyFingerprint = meta.keyFingerprint,
                    identityPublicKey = meta.identityPublicKeyB64,
                    keyStorage = meta.keyStorage,
                    createdAt = meta.createdAt,
                    legacyId = meta.legacyId
                )
            }
            val computed = if (ident != null) computeDecision(now) else {
                HiveNodeStatusDecision(
                    if (lastNodeStatus.isNotBlank()) lastNodeStatus else HiveStatus.RESTARTING,
                    if (signingHalted) HiveStatus.COUNTER_ROLLBACK_REASON else null,
                    null
                ) to HiveStatusInput(
                    engineStartedAtMs = if (engineStartedAtMs == 0L) now else engineStartedAtMs,
                    nowMs = now
                )
            }
            val dec = computed.first
            val input = computed.second
            val since = if (statusSince == 0L) now else statusSince
            val statusUi = HiveStatusUi(
                nodeStatus = dec.nodeStatus,
                since = since,
                battery = HiveBatteryUi(input.batteryLevel.coerceIn(0, 100), input.batteryCharging, dec.batteryPauseReason),
                temperatureC = input.temperatureC,
                storageFreeBytes = input.storageFreeBytes,
                busy = input.busy,
                pauseReason = dec.pauseReason
            )
            val pairingState = pairing?.state(now)
            val windowOpen = pairingState?.get("window_open") == true
            val pairCode = if (windowOpen) pairingState?.get("code") as? String else null
            val pairPort = if (windowOpen) HiveJson.asInt(pairingState?.get("pair_port")) else null
            val pairExpiresAt = if (windowOpen) (HiveJson.asLong(pairingState?.get("expires_at")) ?: 0L) else 0L
            val pairRemaining = if (windowOpen) (HiveJson.asInt(pairingState?.get("expires_in")) ?: 0) else 0

            val pendingRows = ArrayList<HivePendingUi>()
            val pendRaw = pairingState?.get("pending") as? List<*>
            if (pendRaw != null) {
                for (item in pendRaw) {
                    val v = HiveJson.asMap(item) ?: continue
                    val pid = v["pair_id"] as? String ?: continue
                    val peer = HiveJson.asMap(v["peer"]) ?: continue
                    val fp = peer["key_fingerprint"] as? String ?: ""
                    pendingRows.add(
                        HivePendingUi(
                            pid, peer["node_id"] as? String ?: "", peer["name"] as? String ?: "",
                            fp, HiveCrypto.displayFingerprint(fp), v["sas"] as? String ?: "",
                            HiveJson.asLong(v["expires_at"]) ?: 0L,
                            HiveJson.asInt(v["expires_in"]) ?: 0,
                            v["confirmed"] == true
                        )
                    )
                }
            }
            val outgoingRows = ArrayList<HiveOutgoingUi>()
            val outRaw = pairingState?.get("outgoing") as? List<*>
            if (outRaw != null) {
                for (item in outRaw) {
                    val v = HiveJson.asMap(item) ?: continue
                    val pid = v["pair_id"] as? String ?: continue
                    val peer = HiveJson.asMap(v["peer"]) ?: continue
                    val fp = peer["key_fingerprint"] as? String ?: ""
                    outgoingRows.add(
                        HiveOutgoingUi(
                            pid, peer["node_id"] as? String ?: "", peer["name"] as? String ?: "",
                            fp, HiveCrypto.displayFingerprint(fp), v["sas"] as? String ?: "",
                            v["state"] as? String ?: "awaiting_confirm",
                            v["host"] as? String ?: "",
                            HiveJson.asInt(v["pair_port"]) ?: 0,
                            HiveJson.asLong(v["expires_at"]) ?: 0L,
                            HiveJson.asInt(v["expires_in"]) ?: 0,
                            v["last_error"] as? String
                        )
                    )
                }
            }
            val discoveredRows = ArrayList<HiveDiscoveredUi>()
            val discList = discovery?.getDiscovered(now)
            if (discList != null) {
                for (d in discList) {
                    discoveredRows.add(
                        HiveDiscoveredUi(d.nodeId, d.name, d.address, d.port, d.pairing, d.pairPort, d.lastHeardMs, d.capsRevision, d.capsDigest)
                    )
                }
            }

            val trustRows = ArrayList<HiveTrustUi>()
            val recs = trustStore?.listRecords()
            if (recs != null) {
                for (rec in recs) {
                    val fp = rec["key_fingerprint"] as? String ?: ""
                    val nid = rec["peer_node_id"] as? String ?: ""
                    trustRows.add(
                        HiveTrustUi(
                            nodeId = nid,
                            name = (rec["peer_name"] as? String)?.ifBlank { nid.take(8) } ?: "",
                            keyFingerprint = fp,
                            shortFingerprint = HiveCrypto.displayFingerprint(fp),
                            trustStatus = rec["trust_status"] as? String ?: "revoked",
                            pairedAt = HiveJson.asLong(rec["paired_at"]) ?: 0L,
                            revokedAt = HiveJson.asLong(rec["revoked_at"]),
                            address = rec["peer_address"] as? String,
                            port = HiveJson.asInt(rec["peer_port"]),
                            allowedOps = trustStore?.getAllowedOps(nid) ?: emptyList()
                        )
                    )
                }
            }

            val nodeRows = ArrayList<HiveNodeRowUi>()
            if (ident != null) {
                val rawNodes = nodesList()
                val nameById = HashMap<String, String>()
                nameById[ident.nodeId] = ident.name
                for (row in rawNodes) {
                    val nid = row["node_id"] as? String ?: continue
                    val nm = (row["name"] as? String)?.takeIf { it.isNotBlank() } ?: nid.take(8)
                    nameById[nid] = nm
                }
                for (tr in trustRows) {
                    if (!nameById.containsKey(tr.nodeId)) {
                        nameById[tr.nodeId] = tr.name.ifBlank { tr.nodeId.take(8) }
                    }
                }
                for (row in rawNodes) {
                    val src = HiveJson.asMap(row["source"])
                    val kind = src?.get("kind") as? String
                    val hops = HiveJson.asInt(src?.get("hops")) ?: 0
                    val viaIds = HiveJson.asList(src?.get("via"))?.mapNotNull { it as? String } ?: emptyList()
                    val viaNames = viaIds.joinToString(",") { id -> nameById[id]?.ifBlank { id.take(8) } ?: id.take(8) }
                    val sourceText = when (kind) {
                        "direct" -> "direct"
                        "local" -> "local"
                        "relayed" -> if (viaNames.isNotBlank()) "relayed via $viaNames hops=$hops" else "relayed hops=$hops"
                        else -> "unknown"
                    }
                    nodeRows.add(
                        HiveNodeRowUi(
                            nodeId = row["node_id"] as? String ?: "",
                            name = row["name"] as? String ?: "",
                            trustStatus = row["trust_status"] as? String ?: "unknown",
                            signatureValid = row["signature_valid"] as? Boolean,
                            identityVerified = row["identity_verified"] == true,
                            nodeStatus = row["node_status"] as? String ?: "unknown",
                            linkStatus = row["link_status"] as? String ?: "unknown",
                            sessionStatus = row["session_status"] as? String ?: "none",
                            sourceText = sourceText,
                            observedAt = HiveJson.asLong(row["observed_at"]) ?: 0L,
                            localExpiry = HiveJson.asLong(row["local_expiry"]),
                            acceptedCounter = HiveJson.asLong(row["accepted_counter"]),
                            conflict = row["conflict"] == true,
                            isSelf = row["is_self"] == true,
                            capsRevision = HiveJson.asInt(row["caps_revision"]),
                            capsConflict = row["caps_conflict"] == true,
                            sourceKind = kind ?: "unknown"
                        )
                    )
                }
            }

            val guardPaused = app.powerGuard.isPaused()
            val msgSnapshot = lastMessage
            val msgExpiresSnapshot = lastMessageExpiresAtMs
            val currentMessage = msgSnapshot?.takeIf { msgExpiresSnapshot == 0L || now < msgExpiresSnapshot }
            val currentMessageExpiresAt = if (currentMessage != null) msgExpiresSnapshot else 0L
            val next = HiveUiState(
                enabled = _wantedEnabled,
                running = _enabled,
                starting = starting,
                tlsSupported = tlsCheck.supported,
                tlsMessage = tlsCheck.message,
                busy = busyFlag,
                error = lastError,
                message = currentMessage,
                messageExpiresAt = currentMessageExpiresAt,
                identity = idUi,
                status = statusUi,
                capsRevision = capsRevision,
                capsDigest = capsDigest,
                mainPort = mainPort,
                pairingWindowOpen = windowOpen,
                pairCode = pairCode,
                pairPort = pairPort,
                pairExpiresAt = pairExpiresAt,
                pairRemainingSec = pairRemaining,
                pending = pendingRows,
                outgoing = outgoingRows,
                discovered = discoveredRows,
                trust = trustRows,
                nodes = nodeRows,
                guardPaused = guardPaused,
                guardNotice = if (guardPaused) app.powerGuard.pauseReasonText() else null,
                capsDetail = capsDetail,
                accessLog = accessLog
            )
            if (_state.value != next) _state.value = next
        } catch (e: Exception) {
            log("刷新蜂群界面状态失败", e)
        }
    }
}