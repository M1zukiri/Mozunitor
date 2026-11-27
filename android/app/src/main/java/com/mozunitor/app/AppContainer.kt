package com.mozunitor.app

import android.content.Context
import com.mozunitor.app.core.auth.CredentialStore
import com.mozunitor.app.core.device.DeviceBridge
import com.mozunitor.app.core.device.DeviceTokenStore
import com.mozunitor.app.core.panel.PanelProbe
import com.mozunitor.app.core.panel.PanelRepository
import com.mozunitor.app.core.panel.PanelSessionRegistry
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 手动依赖注入容器。每个进程只建一次，由 [MozunitorApplication] 持有。
 * 不引入 Hilt/Koin：依赖关系少，构造函数注入足够。
 */
class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val panels: PanelRepository = PanelRepository(appContext, json)

    /**
     * Keystore 与 EncryptedSharedPreferences 首次创建要读系统密钥库，
     * 延迟到登录页真正需要口令时再付这笔开销，避免拖慢冷启动。
     */
    val credentials: CredentialStore by lazy { CredentialStore(appContext) }

    val sessions: PanelSessionRegistry = PanelSessionRegistry(json)
    val probe: PanelProbe = PanelProbe()

    /** 设备令牌存储；内部加密存储延迟到第一次读取时创建，创建发生在 IO 线程。 */
    val deviceTokens: DeviceTokenStore = DeviceTokenStore(appContext, json)

    /**
     * 进程级设备桥：Activity 与 ViewModel 只驱动 start/stop，不自己 new，
     * 否则配置变更会留下带令牌的旧长轮询任务。
     */
    val deviceBridge: DeviceBridge = DeviceBridge(
        shareRoot = File(appContext.filesDir, DeviceBridge.SHARE_DIR),
        store = deviceTokens,
    )

    init {
        deviceBridge.restore()
    }
}
