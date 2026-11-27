package com.mozunitor.app.core.device

import android.content.Context
import com.mozunitor.app.core.security.PinnedHostnameVerifier
import com.mozunitor.app.core.security.PinnedTrustManager
import com.mozunitor.app.core.security.SecureClientFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.CookieJar
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 设备桥的生命周期：持有一个长轮询任务与当前设备令牌。
 *
 * 通道客户端随任务创建、随任务结束释放；换设备时旧任务先取消，
 * 旧任务晚到的状态不会覆盖新任务的状态。
 */
class DeviceBridge(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(ChannelStatus())
    val status: StateFlow<ChannelStatus> = _status.asStateFlow()

    private val _active = MutableStateFlow<DeviceCredentials?>(null)
    val active: StateFlow<DeviceCredentials?> = _active.asStateFlow()

    private var job: Job? = null
    private var channelClient: DeviceChannelClient? = null

    @Synchronized
    fun start(credentials: DeviceCredentials) {
        stop()

        val trustManager = PinnedTrustManager(credentials.certSha256)
        val hostnameVerifier = PinnedHostnameVerifier()
        val http = SecureClientFactory.pinnedClient(
            trustManager = trustManager,
            cookieJar = CookieJar.NO_COOKIES,
            verifier = hostnameVerifier,
            interceptors = emptyList(),
        ).newBuilder()
            .readTimeout(CHANNEL_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        val executor = try {
            LocalOpExecutor(
                root = File(appContext.filesDir, SHARE_DIR),
                nodeId = credentials.deviceId,
                nodeName = credentials.deviceName,
            )
        } catch (e: IOException) {
            _status.value = ChannelStatus(phase = ChannelPhase.FAILED, lastError = "无法创建共享目录")
            _active.value = null
            return
        }

        val client = DeviceChannelClient(
            baseUrl = credentials.baseUrl,
            credentials = credentials,
            executor = executor,
            http = http,
        )
        channelClient = client
        _active.value = credentials
        job = scope.launch {
            try {
                client.run { status ->
                    if (channelClient === client) _status.value = status
                }
            } finally {
                if (channelClient === client) {
                    channelClient = null
                    _active.value = null
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    companion object {
        private const val SHARE_DIR = "bridge"
        private const val CHANNEL_READ_TIMEOUT_SECONDS = 40L
    }
}
