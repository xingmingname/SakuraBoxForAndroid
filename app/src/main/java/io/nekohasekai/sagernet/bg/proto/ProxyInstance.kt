package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.runBlocking

class ProxyInstance(profile: ProxyEntity, private val service: BaseService.Interface) :
    BoxInstance(profile) {

    var displayProfileName = ServiceNotification.genTitle(profile)

    // for TrafficLooper
    @Volatile var looper: TrafficLooper? = null
        private set
    private var closed = false
    val dashboardName = runCatching { profile.displayName().orEmpty().take(120) }.getOrDefault("")
    val dashboardProtocol = runCatching { profile.displayType() }.getOrDefault("")

    override suspend fun init() {
        super.init()
        Logs.d("Configuration built: ${config.trafficMap.size} traffic groups")
        val statistics = TrafficLooper(service.data, this)
        looper = statistics
        statistics.prepare()
        Logs.d("Plugin configurations prepared: ${pluginConfigs.size}")
    }

    override fun launch() {
        box.setAsMain()
        super.launch() // start box
        looper?.start()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runBlocking {
            looper?.pause()
            try {
                super.close()
            } finally {
                looper?.finish()
                looper = null
            }
        }
    }
}
