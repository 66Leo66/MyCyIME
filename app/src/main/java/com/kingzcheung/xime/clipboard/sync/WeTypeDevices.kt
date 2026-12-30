package com.kingzcheung.xime.clipboard.sync

import android.content.Context
import android.os.Build
import com.kingzcheung.xime.clipboard.sync.wetype.DiskWeTypeImageCache
import com.kingzcheung.xime.clipboard.sync.wetype.InMemoryWeTypeImageCache
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeClient
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeDevice
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeGroup
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeIdentityState
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeIssuePollResult
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeJoinPollResult
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeProtocol
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeStateStore
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeTransport
import com.kingzcheung.xime.plugin.SecureValueCipher
import com.kingzcheung.xime.settings.SettingsPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

sealed interface WeTypePairingUi {
    data object Idle : WeTypePairingUi
    data class Joining(val code: String, val peerName: String? = null) : WeTypePairingUi
    data class IssuingCode(
        val code: String,
        val remainingSeconds: Int,
        val pendingBindId: String? = null,
        val pendingPeerName: String? = null,
        val pendingPeerPlatform: Int = 0,
    ) : WeTypePairingUi
}

/**
 * Native manager for WeType (微信输入法) cross-device clipboard sync.
 *
 * Identity keys and sync cursors are encrypted at rest via [SecureValueCipher] (Android Keystore).
 * Exposes a [WeTypeTransport] implementing `ClipboardSyncPlugin` for CyIME's `ClipboardSyncBridge`.
 */
object WeTypeDevices {
    const val ID = "builtin.wetype.sync"
    private const val PREFS_NAME = "wetype_device_pairing"
    private const val KEY_IDENTITY = "identity_v1"
    private const val KEY_GROUP_CACHE = "group_cache_v1"
    private const val PAIRING_TIMEOUT_SECONDS = 60

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _status = MutableStateFlow("未配对微信输入法设备")
    val status = _status.asStateFlow()

    private val _paired = MutableStateFlow(false)
    val paired = _paired.asStateFlow()

    private val _group = MutableStateFlow<WeTypeGroup?>(null)
    val group = _group.asStateFlow()

    private val _localDeviceName = MutableStateFlow(defaultDeviceName())
    val localDeviceName = _localDeviceName.asStateFlow()

    private val _hasIdentity = MutableStateFlow(false)
    val hasIdentity = _hasIdentity.asStateFlow()

    private val _localUin = MutableStateFlow(0L)
    val localUin = _localUin.asStateFlow()

    private val _pairingUi = MutableStateFlow<WeTypePairingUi>(WeTypePairingUi.Idle)
    val pairingUi = _pairingUi.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    // 手动查组成功时，paired 可能一直是 true；单独通知运行中的同步，不向下次启动重放。
    internal val connectionVerified = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private var pairingJob: Job? = null
    private var activeCancelCode: String? = null
    private var activeCancelBindId: String? = null

    private val prefs
        get() = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val store = object : WeTypeStateStore {
        override fun load(): WeTypeIdentityState? {
            if (!::appContext.isInitialized) return null
            val stored = prefs.getString(KEY_IDENTITY, null) ?: return null
            val decrypted = SecureValueCipher.decrypt(stored) ?: return null
            return runCatching { WeTypeIdentityState.fromJson(JSONObject(decrypted)) }.getOrNull()
        }

        override fun save(state: WeTypeIdentityState) {
            if (!::appContext.isInitialized) return
            // A locked/busy Keystore is not an empty store. Never replace a saved identity
            // with a newly generated one unless the user explicitly cleared it.
            check(state.uin != 0L || !prefs.contains(KEY_IDENTITY)) {
                "无法读取已保存的微信输入法身份，请解锁后刷新设备，不要重复配对"
            }
            val encrypted = SecureValueCipher.encrypt(state.toJson().toString())
            prefs.edit().putString(KEY_IDENTITY, encrypted).apply()
            _hasIdentity.value = true
            _localDeviceName.value = state.deviceName
            _localUin.value = state.uin
        }

        override fun clear() {
            if (!::appContext.isInitialized) return
            prefs.edit().remove(KEY_IDENTITY).remove(KEY_GROUP_CACHE).apply()
            _hasIdentity.value = false
            _localUin.value = 0L
            _localDeviceName.value = defaultDeviceName()
        }
    }

    val client: WeTypeClient by lazy {
        val cache = if (::appContext.isInitialized) {
            DiskWeTypeImageCache(java.io.File(appContext.cacheDir, "wetype_pending"))
        } else {
            InMemoryWeTypeImageCache()
        }
        WeTypeClient(
            store = store,
            imageCache = cache,
            onGroupObserved = { observed -> updateObservedGroup(observed) },
            onPushConnectionChanged = {
                if (_pairingUi.value == WeTypePairingUi.Idle && _paired.value) {
                    _status.value = currentIdleStatus()
                }
            },
        )
    }

    val transport: WeTypeTransport by lazy { WeTypeTransport(client) }

    fun initialize(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        val identity = store.load()
        if (identity == null && prefs.contains(KEY_IDENTITY)) {
            _hasIdentity.value = true
            _status.value = "暂时无法读取本机身份，请解锁后刷新设备"
            return
        }
        if (identity != null) {
            _hasIdentity.value = true
            _localDeviceName.value = identity.deviceName
            _localUin.value = identity.uin
        } else {
            _hasIdentity.value = false
            _localDeviceName.value = defaultDeviceName()
            _localUin.value = 0L
        }
        val cached = if (identity == null) {
            prefs.edit().remove(KEY_GROUP_CACHE).apply()
            null
        } else loadCachedGroup()
        if (identity != null && identity.uin > 0L && cached != null && isGroupPaired(cached, identity.uin)) {
            _group.value = cached
            _paired.value = true
            _status.value = pairedSummary(cached, identity.uin)
        } else {
            _group.value = cached
            _paired.value = false
            _status.value = if (identity != null) "已创建本机身份，尚未配对设备" else "未配对微信输入法设备"
        }
    }

    fun isReadyForSync(): Boolean = _paired.value && _localUin.value > 0L

    fun joinWithCode(rawCode: String, deviceNameInput: String) {
        val code = try {
            WeTypeProtocol.validatePairingCode(rawCode)
        } catch (e: Exception) {
            _error.value = e.message ?: "请输入 6 位数字配对码"
            return
        }
        val chosenName = deviceNameInput.trim().ifEmpty { defaultDeviceName() }
        cancelPairingInternal(clearError = true)
        _busy.value = true
        _status.value = "正在向微信输入法发起配对…"
        _pairingUi.value = WeTypePairingUi.Joining(code)

        pairingJob = scope.launch {
            try {
                client.ensureIdentity(chosenName)
                val session = client.startJoin(code)
                activeCancelBindId = session.bindId
                _pairingUi.value = WeTypePairingUi.Joining(code, session.peerName)
                _status.value = "已发送配对请求，请在「${session.peerName}」上确认"

                val deadlineMs = System.currentTimeMillis() + PAIRING_TIMEOUT_SECONDS * 1000L
                while (isActive && System.currentTimeMillis() < deadlineMs) {
                    when (val result = client.pollJoin(session)) {
                        WeTypeJoinPollResult.Pending -> delay(2_000L)
                        is WeTypeJoinPollResult.Paired -> {
                            activeCancelBindId = null
                            _pairingUi.value = WeTypePairingUi.Idle
                            _error.value = null
                            updateObservedGroup(result.group)
                            return@launch
                        }
                        WeTypeJoinPollResult.Cancelled -> {
                            activeCancelBindId = null
                            _pairingUi.value = WeTypePairingUi.Idle
                            _error.value = "对方已取消或拒绝本次配对"
                            _status.value = currentIdleStatus()
                            return@launch
                        }
                    }
                }
                client.cancelPairing(bindId = session.bindId)
                activeCancelBindId = null
                _pairingUi.value = WeTypePairingUi.Idle
                _error.value = "等待对方确认超时，请重新配对"
                _status.value = currentIdleStatus()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                activeCancelBindId = null
                _pairingUi.value = WeTypePairingUi.Idle
                _error.value = e.message ?: "配对失败，请重试"
                _status.value = currentIdleStatus()
            } finally {
                _busy.value = false
            }
        }
    }

    fun startIssueCode(deviceNameInput: String) {
        val chosenName = deviceNameInput.trim().ifEmpty { defaultDeviceName() }
        cancelPairingInternal(clearError = true)
        _busy.value = true
        _status.value = "正在获取 6 位配对码…"

        pairingJob = scope.launch {
            try {
                client.ensureIdentity(chosenName)
                val issue = client.requestPairingCode()
                activeCancelCode = issue.code
                val startedAt = System.currentTimeMillis()
                _status.value = "请在官方微信输入法中输入 6 位配对码"
                _pairingUi.value = WeTypePairingUi.IssuingCode(issue.code, PAIRING_TIMEOUT_SECONDS)
                // Code is issued and we are now passively waiting/polling; keep Confirm button clickable.
                _busy.value = false

                var lastPollAt = 0L
                while (isActive) {
                    val elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000L).toInt()
                    val remaining = (PAIRING_TIMEOUT_SECONDS - elapsedSec).coerceAtLeast(0)
                    val cur = _pairingUi.value as? WeTypePairingUi.IssuingCode ?: break
                    if (remaining == 0) {
                        client.cancelPairing(code = issue.code)
                        activeCancelCode = null
                        _pairingUi.value = WeTypePairingUi.Idle
                        _error.value = "配对码已过期，请重新生成"
                        _status.value = currentIdleStatus()
                        return@launch
                    }
                    _pairingUi.value = cur.copy(remainingSeconds = remaining)
                    val now = System.currentTimeMillis()
                    if (now - lastPollAt >= 2_000L) {
                        lastPollAt = now
                        when (val poll = client.pollIssuedCode(issue)) {
                            WeTypeIssuePollResult.AwaitingPeer -> {
                                _pairingUi.value = WeTypePairingUi.IssuingCode(issue.code, remaining)
                            }
                            is WeTypeIssuePollResult.ConfirmationRequired -> {
                                _pairingUi.value = WeTypePairingUi.IssuingCode(
                                    code = issue.code,
                                    remainingSeconds = remaining,
                                    pendingBindId = poll.bindId,
                                    pendingPeerName = poll.peerName,
                                    pendingPeerPlatform = poll.peerPlatform,
                                )
                                _status.value = "「${poll.peerName}」请求加入，请确认"
                            }
                            WeTypeIssuePollResult.CodeUnavailable -> {
                                activeCancelCode = null
                                _pairingUi.value = WeTypePairingUi.Idle
                                _error.value = "配对码已失效，请重新生成"
                                _status.value = currentIdleStatus()
                                return@launch
                            }
                        }
                    }
                    delay(1_000L)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                activeCancelCode = null
                _pairingUi.value = WeTypePairingUi.Idle
                _error.value = e.message ?: "生成配对码失败"
                _status.value = currentIdleStatus()
                _busy.value = false
            }
        }
    }

    fun confirmIssuedPairing() {
        val current = _pairingUi.value as? WeTypePairingUi.IssuingCode ?: return
        val bindId = current.pendingBindId ?: return
        pairingJob?.cancel()
        pairingJob = null
        _busy.value = true
        _error.value = null
        _status.value = "正在确认配对…"
        scope.launch {
            try {
                val group = client.confirmIssuedPairing(bindId)
                activeCancelCode = null
                _pairingUi.value = WeTypePairingUi.Idle
                updateObservedGroup(group)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                _error.value = e.message ?: "确认配对失败"
                _status.value = currentIdleStatus()
            } finally {
                _busy.value = false
            }
        }
    }

    fun cancelPairing() {
        cancelPairingInternal(clearError = true)
        _status.value = currentIdleStatus()
    }

    fun refreshDevices() {
        if (!_hasIdentity.value) {
            _error.value = null
            _status.value = "未配对微信输入法设备"
            return
        }
        _busy.value = true
        _error.value = null
        _status.value = "正在刷新已配对设备…"
        scope.launch {
            try {
                client.fetchGroup(refreshSession = true)
                if (isReadyForSync()) connectionVerified.tryEmit(Unit)
                _status.value = currentIdleStatus()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                _error.value = e.message ?: "刷新设备列表失败"
                _status.value = currentIdleStatus()
            } finally {
                _busy.value = false
            }
        }
    }

    fun testConnection() {
        if (!_hasIdentity.value) {
            _error.value = "尚未配对设备"
            return
        }
        _busy.value = true
        _error.value = null
        _status.value = "正在测试连接…"
        scope.launch {
            try {
                val failure = transport.testConnection()
                if (failure == null) {
                    connectionVerified.tryEmit(Unit)
                    _error.value = null
                    _status.value = "连接正常 · ${currentIdleStatus()}"
                } else {
                    _error.value = failure
                    _status.value = currentIdleStatus()
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun resetIdentity() {
        cancelPairingInternal(clearError = true)
        _busy.value = true
        scope.launch {
            try {
                client.resetIdentity()
                transport.resetLoopGuard()
                _group.value = null
                _paired.value = false
                _status.value = "已清除本机配对身份"
                if (::appContext.isInitialized &&
                    SettingsPreferences.getClipboardSyncPluginId(appContext) == ID
                ) {
                    SettingsPreferences.setClipboardSyncEnabled(appContext, false)
                }
            } finally {
                _busy.value = false
            }
        }
    }

    private fun cancelPairingInternal(clearError: Boolean) {
        pairingJob?.cancel()
        pairingJob = null
        val code = activeCancelCode
        val bindId = activeCancelBindId
        activeCancelCode = null
        activeCancelBindId = null
        _busy.value = false
        _pairingUi.value = WeTypePairingUi.Idle
        if (clearError) _error.value = null
        if (code != null || bindId != null) {
            scope.launch { client.cancelPairing(code = code, bindId = bindId) }
        }
    }

    private fun updateObservedGroup(group: WeTypeGroup?) {
        val own = client.currentState()?.uin ?: _localUin.value
        _group.value = group
        val ok = group != null && own > 0L && isGroupPaired(group, own)
        _paired.value = ok
        saveCachedGroup(if (ok) group else null)
        if (_pairingUi.value == WeTypePairingUi.Idle) {
            _status.value = currentIdleStatus()
        }
    }

    private fun currentIdleStatus(): String {
        val g = _group.value
        val own = _localUin.value
        return when {
            g != null && own > 0L && isGroupPaired(g, own) -> pairedSummary(g, own)
            _hasIdentity.value -> "已创建本机身份，尚未配对设备"
            else -> "未配对微信输入法设备"
        }
    }

    private fun isGroupPaired(group: WeTypeGroup, ownUin: Long): Boolean =
        group.devices.any { it.uin == ownUin } && group.devices.any { it.uin != ownUin }

    private fun pairedSummary(group: WeTypeGroup, ownUin: Long): String {
        val peers = group.devices.filter { it.uin != ownUin }
        val names = peers.joinToString("、") { it.name }.ifEmpty { "${peers.size} 台设备" }
        val mode = if (client.pushConnected.value) " · 实时推送" else ""
        return "已配对 $names$mode"
    }

    private fun saveCachedGroup(group: WeTypeGroup?) {
        if (!::appContext.isInitialized) return
        if (group == null) {
            prefs.edit().remove(KEY_GROUP_CACHE).apply()
            return
        }
        val arr = JSONArray()
        group.devices.forEach { d ->
            arr.put(
                JSONObject()
                    .put("uin", d.uin)
                    .put("name", d.name)
                    .put("platform", d.platform)
                    .put("support_file_transfer", d.supportsFileTransfer)
            )
        }
        val root = JSONObject().put("id", group.id).put("devices", arr)
        // Device names and account identifiers deserve the same protection as the identity.
        val encrypted = runCatching { SecureValueCipher.encrypt(root.toString()) }.getOrNull() ?: return
        prefs.edit().putString(KEY_GROUP_CACHE, encrypted).apply()
    }

    private fun loadCachedGroup(): WeTypeGroup? {
        if (!::appContext.isInitialized) return null
        val raw = prefs.getString(KEY_GROUP_CACHE, null) ?: return null
        return runCatching {
            // Migrate the old plaintext cache on first read.
            val legacy = raw.startsWith("{")
            val root = JSONObject(if (legacy) raw else SecureValueCipher.decrypt(raw) ?: return null)
            val id = root.getLong("id")
            val arr = root.getJSONArray("devices")
            val devices = (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                WeTypeDevice(
                    uin = obj.getLong("uin"),
                    name = obj.getString("name"),
                    platform = obj.optInt("platform", 0),
                    supportsFileTransfer = obj.optBoolean("support_file_transfer", false),
                )
            }
            WeTypeGroup(id, devices).also { if (legacy) saveCachedGroup(it) }
        }.getOrElse {
            prefs.edit().remove(KEY_GROUP_CACHE).apply()
            null
        }
    }

    private fun defaultDeviceName(): String {
        val model = runCatching { Build.MODEL?.trim() }.getOrNull().orEmpty()
        return if (model.isNotEmpty()) "$model (CyIME)" else "CyIME Android"
    }
}
