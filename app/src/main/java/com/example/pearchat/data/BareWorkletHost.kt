package com.example.pearchat.data

import android.content.Context
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * `bare-kit` Android (Worklet + IPC) calisma zamanini `assets/worklet.bundle.js` ile
 * guvenli sekilde baslatir, yasam dongusunu (foreground/background/shutdown) yonetir
 * ve native ikililer yoksa uygulamayi cokertmeden yerel moda gecer.
 */
class BareWorkletHost(
    private val context: Context,
    private val bridge: PearWorkletBridge
) {
    enum class StartStatus {
        STARTED,
        ALREADY_RUNNING,
        NOT_BUNDLED,
        FAILED
    }

    private val lifecycleMutex = Mutex()
    private var workletInstance: Any? = null
    private var ipcInstance: Any? = null
    private var isSuspended = false

    suspend fun startIfNeeded(): StartStatus = lifecycleMutex.withLock {
        if (workletInstance != null && bridge.snapshot.value.isNativeWorkletAttached) {
            if (isSuspended) {
                resumeInternal()
            }
            return@withLock StartStatus.ALREADY_RUNNING
        }

        val bundleExists = runCatching {
            context.assets.open(BUNDLE_ASSET_NAME).use { true }
        }.getOrDefault(false)

        if (!bundleExists) {
            bridge.markLocalFallbackMode()
            return@withLock StartStatus.NOT_BUNDLED
        }

        val workletClass = runCatching { Class.forName(CLASS_BARE_WORKLET) }.getOrNull()
        val ipcClass = runCatching { Class.forName(CLASS_BARE_IPC) }.getOrNull()
        if (workletClass == null || ipcClass == null) {
            bridge.markLocalFallbackMode()
            return@withLock StartStatus.NOT_BUNDLED
        }

        return@withLock runCatching {
            val storageDir = File(context.filesDir, CORESTORE_DIR_NAME).apply { mkdirs() }
            val worklet = instantiateWorklet(workletClass)

            context.assets.open(BUNDLE_ASSET_NAME).use { bundleStream ->
                startWorkletProcess(workletClass, worklet, bundleStream, storageDir.absolutePath)
            }

            val ipc = ipcClass.getConstructor(workletClass).newInstance(worklet)
            val (ipcInput, ipcOutput) = resolveIpcStreams(ipc)

            workletInstance = worklet
            ipcInstance = ipc
            isSuspended = false

            bridge.attachBareIpc(ipcInput, ipcOutput)
            StartStatus.STARTED
        }.getOrElse {
            terminateInternal()
            bridge.reportWorkletIssue("P2P servisi başlatılamadı. Bağlantınızı kontrol edip tekrar deneyin.")
            StartStatus.FAILED
        }
    }

    suspend fun onForeground() {
        val status = startIfNeeded()
        if (status == StartStatus.ALREADY_RUNNING || status == StartStatus.STARTED) {
            bridge.syncStateFromWorklet()
        }
    }

    suspend fun onBackground(hasActiveCall: Boolean) = lifecycleMutex.withLock {
        if (hasActiveCall) return@withLock
        val worklet = workletInstance ?: return@withLock
        runCatching {
            worklet.javaClass.methods
                .firstOrNull { it.name == "suspend" && it.parameterCount == 0 }
                ?.invoke(worklet)
            isSuspended = true
        }
    }

    suspend fun reconnect(): StartStatus {
        lifecycleMutex.withLock {
            terminateInternal()
        }
        return startIfNeeded()
    }

    suspend fun shutdown() = lifecycleMutex.withLock {
        runCatching { bridge.sendShutdownAndDetach() }
        terminateInternal()
    }

    private fun resumeInternal() {
        val worklet = workletInstance ?: return
        runCatching {
            worklet.javaClass.methods
                .firstOrNull { it.name == "resume" && it.parameterCount == 0 }
                ?.invoke(worklet)
            isSuspended = false
        }
    }

    private fun terminateInternal() {
        val ipc = ipcInstance
        ipcInstance = null
        if (ipc != null) {
            runCatching {
                ipc.javaClass.methods
                    .firstOrNull { it.name == "close" && it.parameterCount == 0 }
                    ?.invoke(ipc)
            }
        }

        val worklet = workletInstance
        workletInstance = null
        isSuspended = false
        if (worklet != null) {
            runCatching {
                worklet.javaClass.methods
                    .firstOrNull { it.name == "terminate" && it.parameterCount == 0 }
                    ?.invoke(worklet)
            }
        }
    }

    private fun instantiateWorklet(workletClass: Class<*>): Any {
        val noArg = workletClass.constructors.firstOrNull { it.parameterCount == 0 }
        if (noArg != null) return noArg.newInstance()
        val oneArg = workletClass.constructors.firstOrNull { it.parameterCount == 1 }
            ?: error("Uygun Worklet kurucusu bulunamadı.")
        return oneArg.newInstance(null)
    }

    private fun startWorkletProcess(
        workletClass: Class<*>,
        worklet: Any,
        bundleStream: InputStream,
        storagePath: String
    ) {
        val args = arrayOf(storagePath)
        val startWithArgs = workletClass.methods.firstOrNull { method ->
            method.name == "start" &&
                method.parameterCount == 3 &&
                method.parameterTypes[0] == String::class.java &&
                InputStream::class.java.isAssignableFrom(method.parameterTypes[1])
        }
        if (startWithArgs != null) {
            startWithArgs.invoke(worklet, "/$BUNDLE_ASSET_NAME", bundleStream, args)
            return
        }

        val startTwoArgs = workletClass.methods.firstOrNull { method ->
            method.name == "start" &&
                method.parameterCount == 2 &&
                method.parameterTypes[0] == String::class.java &&
                InputStream::class.java.isAssignableFrom(method.parameterTypes[1])
        }
        if (startTwoArgs != null) {
            startTwoArgs.invoke(worklet, "/$BUNDLE_ASSET_NAME", bundleStream)
            return
        }

        error("BareKit Worklet.start metodu bulunamadı.")
    }

    private fun resolveIpcStreams(ipc: Any): Pair<InputStream, OutputStream> {
        val directIn = invokeStreamGetter(ipc, listOf("getInputStream", "toInputStream", "inputStream")) as? InputStream
        val directOut = invokeStreamGetter(ipc, listOf("getOutputStream", "toOutputStream", "outputStream")) as? OutputStream
        if (directIn != null && directOut != null) {
            return directIn to directOut
        }

        val pfd = invokeStreamGetter(ipc, listOf("getFileDescriptor", "toFileDescriptor", "descriptor")) as? ParcelFileDescriptor
        if (pfd != null) {
            return ParcelFileDescriptor.AutoCloseInputStream(pfd) to
                ParcelFileDescriptor.AutoCloseOutputStream(pfd)
        }

        error("BareKit IPC akışları çözümlenemedi.")
    }

    private fun invokeStreamGetter(target: Any, names: List<String>): Any? {
        for (name in names) {
            val method = target.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == 0 }
            if (method != null) {
                val res = runCatching { method.invoke(target) }.getOrNull()
                if (res != null) return res
            }
        }
        return null
    }

    companion object {
        const val BUNDLE_ASSET_NAME = "worklet.bundle.js"
        private const val CORESTORE_DIR_NAME = "pearchat-corestore"
        private const val CLASS_BARE_WORKLET = "to.holepunch.bare.kit.Worklet"
        private const val CLASS_BARE_IPC = "to.holepunch.bare.kit.IPC"
    }
}
