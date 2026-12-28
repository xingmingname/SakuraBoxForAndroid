package io.nekohasekai.sagernet.bg

import android.os.RemoteException
import io.nekohasekai.sagernet.aidl.IUrlTestCallback
import io.nekohasekai.sagernet.bg.BaseService.Data
import io.nekohasekai.sagernet.bg.BaseService.State
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.readableMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import libcore.Libcore
import moe.matsuri.nb4a.Protocols
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A single bounded native URL test owned by the service Binder scope. */
internal class ServiceUrlTest(
    private val scope: CoroutineScope,
    private val serviceData: () -> Data?,
) {
    private val running = AtomicBoolean()
    private val selectionGeneration = AtomicLong()

    fun selectionChanged() {
        selectionGeneration.incrementAndGet()
    }

    fun start(callback: IUrlTestCallback) {
        val data = serviceData()
        val proxy = data?.proxy
        if (data?.state != State.Connected || proxy == null) {
            complete(callback, -1, "core not started")
            return
        }
        if (!running.compareAndSet(false, true)) {
            complete(callback, -1, "connection test already running")
            return
        }

        val generation = selectionGeneration.get()
        val url = DataStore.connectionTestURL
        fun isCurrent() = serviceData() === data && data.proxy === proxy &&
            data.state == State.Connected && selectionGeneration.get() == generation

        scope.launch(Dispatchers.IO) {
            if (!isCurrent()) {
                complete(callback, -1, "core or selected outbound changed")
                return@launch
            }
            val result = runCatching { Libcore.urlTest(proxy.box, url, 3000) }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            ensureActive()
            if (!isCurrent()) {
                complete(callback, -1, "core or selected outbound changed")
                return@launch
            }
            complete(
                callback, result.getOrDefault(-1),
                result.exceptionOrNull()?.readableMessage?.let(Protocols::genFriendlyMsg),
            )
        }.invokeOnCompletion { running.set(false) }
    }

    private fun complete(callback: IUrlTestCallback, delay: Int, error: String?) {
        try {
            callback.completed(delay, error)
        } catch (_: RemoteException) {
            // The requester went away.
        }
    }
}
