package io.nekohasekai.sagernet.bg

import android.os.Build
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.MainThread
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.utils.Commandline
import kotlinx.coroutines.*
import libcore.Libcore
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread

class GuardedProcessPool(private val onFatal: suspend (IOException) -> Unit) : CoroutineScope {
    companion object {
        private val pid by lazy {
            Class.forName("java.lang.ProcessManager\$ProcessImpl").getDeclaredField("pid")
                .apply { isAccessible = true }
        }
    }

    private inner class Guard(
        private val cmd: List<String>,
        private val env: Map<String, String> = mapOf()
    ) {
        private lateinit var process: Process

        private fun streamLogger(input: InputStream, logger: (String) -> Unit) = try {
            input.bufferedReader().forEachLine(logger)
        } catch (_: IOException) {
        }    // ignore

        fun start() {
            process = ProcessBuilder(cmd).directory(SagerNet.application.noBackupFilesDir).apply {
                environment().putAll(env)
            }.start()
        }

        @DelicateCoroutinesApi
        suspend fun looper() {
            val cmdName = File(cmd.first()).nameWithoutExtension
            try {
                while (true) {
                    val startTime = SystemClock.elapsedRealtime()
                    val exitCode = waitForExit(process, cmdName)
                    currentCoroutineContext().ensureActive()
                    when {
                        SystemClock.elapsedRealtime() - startTime < 1000 -> throw IOException(
                            "$cmdName exits too fast (exit code: $exitCode)"
                        )

                        exitCode == 128 + OsConstants.SIGKILL -> Logs.w("$cmdName was killed")
                        else -> Logs.w(IOException("$cmdName unexpectedly exits with code $exitCode"))
                    }
                    Logs.i("restart process: ${Commandline.toString(cmd)} (last exit code: $exitCode)")
                    start()
                }
            } catch (e: IOException) {
                Logs.w("error occurred. stop guard: ${Commandline.toString(cmd)}")
                GlobalScope.launch(Dispatchers.Main) { onFatal(e) }
            }
        }

        private suspend fun waitForExit(child: Process, name: String): Int {
            // A cancelled receiver must not lose the only exit signal during shutdown.
            val exit = CompletableDeferred<Int>()
            thread(name = "stderr-$name") {
                streamLogger(child.errorStream) { Libcore.nekoLogPrintln("[$name] $it") }
            }
            thread(name = "stdout-$name") {
                try {
                    streamLogger(child.inputStream) { Libcore.nekoLogPrintln("[$name] $it") }
                } finally {
                    exit.complete(child.waitFor())
                }
            }
            try {
                return exit.await()
            } finally {
                if (!exit.isCompleted) withContext(NonCancellable) {
                    if (Build.VERSION.SDK_INT < 24) {
                        try {
                            Os.kill(pid.get(child) as Int, OsConstants.SIGTERM)
                        } catch (e: ErrnoException) {
                            if (e.errno != OsConstants.ESRCH) Logs.w(e)
                        } catch (e: ReflectiveOperationException) {
                            Logs.w(e)
                        }
                        if (withTimeoutOrNull(500) { exit.await() } != null) return@withContext
                    }
                    child.destroy()
                    if (Build.VERSION.SDK_INT >= 26) {
                        if (withTimeoutOrNull(1000) { exit.await() } != null) return@withContext
                        child.destroyForcibly()
                    }
                    exit.await()
                }
            }
        }
    }

    override val coroutineContext = Dispatchers.Main.immediate + Job()
    var processCount = 0

    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(
        cmd: List<String>,
        env: MutableMap<String, String> = mutableMapOf(),
    ) {
        Logs.i("start process: ${Commandline.toString(cmd)}")
        Guard(cmd, env).apply {
            start() // if start fails, IOException will be thrown directly
            // A test can close this pool before Main dispatches the newly started child.
            launch(start = CoroutineStart.ATOMIC) { looper() }
        }
        processCount += 1
    }

    @MainThread
    fun close(scope: CoroutineScope) {
        cancel()
        coroutineContext[Job]!!.also { job -> scope.launch { job.cancelAndJoin() } }
    }
}
