package com.mozunitor.app

import android.content.Context
import com.mozunitor.app.core.auth.CredentialStore
import com.mozunitor.app.core.device.ArchiveStore
import com.mozunitor.app.core.device.DeviceBridge
import com.mozunitor.app.core.device.DeviceKeyStore
import com.mozunitor.app.core.device.DeviceTokenStore
import com.mozunitor.app.core.device.ShareRootStore
import com.mozunitor.app.core.device.TombstoneStore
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

    /** 长期设备标识：重复配对时让服务端复用同一设备 id。 */
    val deviceKeys: DeviceKeyStore = DeviceKeyStore(appContext)

    /** 接收目录选择：默认应用私有目录，可由用户改成 SAF 文档树。 */
    val shareRoots: ShareRootStore = ShareRootStore(appContext)

    /** 删除记忆与清单快照；放在应用私有目录，跟随共享根切换清空。 */
    val tombstones: TombstoneStore = TombstoneStore(File(appContext.filesDir, BRIDGE_STATE_DIR))

    /** 旧版本归档；固定在应用私有目录，不随共享根切换。 */
    val archives: ArchiveStore = ArchiveStore(appContext)

    /**
     * 进程级设备桥：Activity 与 ViewModel 只驱动 start/stop，不自己 new，
     * 否则配置变更会留下带令牌的旧长轮询任务。
     */
    val deviceBridge: DeviceBridge = DeviceBridge(
        provideShareBackend = { shareRoots.backend() },
        store = deviceTokens,
        tombstones = tombstones,
        archive = archives,
    )

    init {
        deviceBridge.restore()
    }

    private companion object {
        const val BRIDGE_STATE_DIR = "bridge-state"
    }
}
