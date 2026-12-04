package com.mozunitor.app.core.device

import com.mozunitor.app.core.security.PinnedHostnameVerifier
import com.mozunitor.app.core.security.PinnedTrustManager
import com.mozunitor.app.core.security.SecureClientFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.CookieJar
import java.util.concurrent.TimeUnit

/**
 * 设备桥的生命周期：持有一个长轮询任务与当前设备令牌。
 *
 * 进程内只应该有一个实例（由 [com.mozunitor.app.AppContainer] 持有）。通道客户端与
 * 协程作用域随一次 start 创建，stop 取消作用域并置空；重复 stop 是幂等的。
 *
 * 共享根由 [provideShareBackend] 在每次 start 时解析：SAF 选择存在 DataStore 里，
 * 切换目录后调用 [restart] 让新根生效。解析失败时通道进入 FAILED 并清空 active。
 *
 * 通道因 401 或 403 `E_DEVICE` 终止时删除该设备的本地令牌；其它 403、网络、429、409 与证书错误保留令牌。
 * 被拒凭据记入 [rejected]，删除令牌后仍保留，直到重新配对或 [clearRejected]。
 */
class DeviceBridge(
    private val provideShareBackend: suspend () -> ShareBackend,
    private val store: DeviceTokenStore? = null,
    private val tombstones: TombstoneStore? = null,
    private val archive: ArchiveStore? = null,
) {

    private val _status = MutableStateFlow(ChannelStatus())
    val status: StateFlow<ChannelStatus> = _status.asStateFlow()

    private val _active = MutableStateFlow<DeviceCredentials?>(null)
    val active: StateFlow<DeviceCredentials?> = _active.asStateFlow()

    private val _rejected = MutableStateFlow<List<DeviceCredentials>>(emptyList())

    /** 本进程内收到 401 或 403 `E_DEVICE` 的设备凭据；配对页据此显示失效卡片。 */
    val rejected: StateFlow<List<DeviceCredentials>> = _rejected.asStateFlow()

    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private var channelClient: DeviceChannelClient? = null
    private var restoreJob: Job? = null

    /** 共享根已切换，等下一次通道启动时清空删除记忆。 */
    private var pendingReset = false

    /** 进程启动时恢复上次的通道；没有令牌或 Keystore 不可用时什么都不做。 */
    fun restore() {
        val tokenStore = store ?: return
        if (_active.value != null) return
        restoreJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val credentials = runCatching { tokenStore.list().firstOrNull() }.getOrNull() ?: return@launch
            start(credentials)
        }
    }

    @Synchronized
    fun start(credentials: DeviceCredentials) {
        startLocked(credentials, resetTombstones = false)
    }

    private fun startLocked(credentials: DeviceCredentials, resetTombstones: Boolean) {
        val current = _active.value
        if (job?.isActive == true && current?.panelId == credentials.panelId &&
            current.deviceId == credentials.deviceId
        ) {
            return
        }
        val resetStore = resetTombstones || pendingReset
        pendingReset = false
        cancelLocked()

        val trustManager = PinnedTrustManager(credentials.certSha256)
        val http = SecureClientFactory.pinnedClient(
            trustManager = trustManager,
            cookieJar = CookieJar.NO_COOKIES,
            verifier = PinnedHostnameVerifier(),
            interceptors = emptyList(),
        ).newBuilder()
            .readTimeout(CHANNEL_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var client: DeviceChannelClient? = null
        var tokenRejected = false
        scope = newScope
        _active.value = credentials
        _status.value = ChannelStatus(phase = ChannelPhase.STARTING)
        job = newScope.launch {
            if (resetStore) tombstones?.reset()
            try {
                val executor = try {
                    LocalOpExecutor(
                        backend = provideShareBackend(),
                        nodeId = credentials.deviceId,
                        nodeName = credentials.deviceName,
                        tombstones = tombstones,
                        archive = archive,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = if (e is SecurityException) "目录权限已失效" else "无法创建共享目录"
                    if (currentCoroutineContext().isActive) failStart(message)
                    return@launch
                }

                val channel = DeviceChannelClient(
                    baseUrl = credentials.baseUrl,
                    credentials = credentials,
                    executor = executor,
                    http = http,
                    trustManager = trustManager,
                )
                client = channel
                channelClient = channel
                channel.run { status ->
                    if (channelClient === channel) {
                        if (status.phase == ChannelPhase.FAILED && status.tokenRejected) {
                            tokenRejected = true
                            _rejected.update { list ->
                                list.filterNot {
                                    it.panelId == credentials.panelId && it.deviceId == credentials.deviceId
                                } + credentials
                            }
                        }
                        _status.value = status
                    }
                }
            } finally {
                val finished = client
                if (finished != null && channelClient === finished) {
                    channelClient = null
                    _active.value = null
                    val stored = store
                    val current = if (tokenRejected && stored != null) {
                        runCatching { stored.list() }.getOrNull()
                            ?.firstOrNull {
                                it.panelId == credentials.panelId && it.deviceId == credentials.deviceId
                            }
                    } else {
                        null
                    }
                    if (current?.token == credentials.token) {
                        stored?.remove(credentials.panelId, credentials.deviceId)
                    }
                }
            }
        }
    }

    /** 共享根切换后重启当前通道；没有活动通道时把清空留到下次启动。 */
    @Synchronized
    fun restart() {
        pendingReset = true
        val credentials = _active.value ?: return
        stop()
        startLocked(credentials, resetTombstones = false)
    }

    /** 重新配对或「忘记」后清除该设备的失效卡片；其它设备不受影响。 */
    fun clearRejected(panelId: String, deviceId: String) {
        _rejected.update { list ->
            list.filterNot { it.panelId == panelId && it.deviceId == deviceId }
        }
    }

    @Synchronized
    fun stop() {
        val hadChannel = job != null || _active.value != null
        cancelLocked()
        _active.value = null
        if (hadChannel || _status.value.phase != ChannelPhase.STOPPED) {
            _status.value = _status.value.copy(phase = ChannelPhase.STOPPED)
        }
    }

    private fun failStart(message: String) {
        _status.value = ChannelStatus(phase = ChannelPhase.FAILED, lastError = message)
        _active.value = null
    }

    private fun cancelLocked() {
        restoreJob?.cancel()
        restoreJob = null
        job?.cancel()
        job = null
        channelClient = null
        scope?.cancel()
        scope = null
    }

    companion object {
        const val SHARE_DIR = "bridge"
        private const val CHANNEL_READ_TIMEOUT_SECONDS = 40L
    }
}
