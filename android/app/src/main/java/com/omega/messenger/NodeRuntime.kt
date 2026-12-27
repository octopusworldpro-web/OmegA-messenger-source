package com.omega.messenger

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

object NodeRuntime {
    private const val TAG = "OmegANodeRuntime"
    private val started = AtomicBoolean(false)
    private val bridgeVerificationStarted = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var lastStatus: String = "Embedded Node.js runtime not started"
    // Keep the visible Activity subscribed when Android recreates it while Node is already running.
    @Volatile private var statusListener: ((String) -> Unit)? = null

    @Volatile private var librariesLoaded = false

    @Synchronized
    private fun ensureLibrariesLoaded() {
        if (librariesLoaded) return
        System.loadLibrary("node")
        System.loadLibrary("omega-node")
        librariesLoaded = true
    }

    /**
     * Copy bundled native-module assets into the private runtime tree. Files are
     * written atomically and unchanged files are left untouched.
     */
    private fun copyAssetTree(context: Context, assetPath: String, destination: File) {
        val children = context.assets.list(assetPath) ?: emptyArray()
        if (children.isNotEmpty()) {
            if (!destination.exists() && !destination.mkdirs()) {
                throw IllegalStateException("Runtime asset directory could not be created")
            }
            children.forEach { child ->
                copyAssetTree(context, "$assetPath/$child", File(destination, child))
            }
            return
        }

        val bytes = try {
            context.assets.open(assetPath).use { it.readBytes() }
        } catch (_: java.io.FileNotFoundException) {
            if (!destination.exists() && !destination.mkdirs()) {
                throw IllegalStateException("Runtime asset directory could not be created")
            }
            return
        }
        try {
            destination.parentFile?.let {
                if (!it.exists() && !it.mkdirs()) {
                    throw IllegalStateException("Runtime asset parent directory could not be created")
                }
            }
            val root = AppStorage.root(context)
            val relativePath = destination.relativeTo(root).invariantSeparatorsPath
            val existing = if (destination.isFile && destination.length() == bytes.size.toLong()) {
                runCatching { destination.readBytes() }.getOrNull()
            } else null
            try {
                if (existing == null || !existing.contentEquals(bytes)) {
                    AppStorage.write(context, relativePath, bytes)
                }
            } finally {
                existing?.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }

    private external fun startNode(scriptPath: String, dataDirectory: String): Int

    fun start(context: Context, onStatus: (String) -> Unit) {
        // A second Activity may attach while the process-wide runtime is already booting.
        // Replace the old Activity callback so future ready/failure updates reach the visible screen.
        statusListener = onStatus
        if (!started.compareAndSet(false, true)) {
            mainHandler.post { statusListener?.invoke(lastStatus) }
            return
        }

        val appContext = context.applicationContext
        // Runtime extraction, storage migration and native-library loading can be
        // expensive on first launch. Never perform them on Android's main thread.
        Thread({ startOnWorker(appContext, onStatus) }, "omega-runtime-bootstrap").apply {
            isDaemon = true
            start()
        }
    }

    private fun startOnWorker(appContext: Context, onStatus: (String) -> Unit) {
        AppDebugLog.initialize(appContext)
        AppDebugLog.record("INFO", "Runtime", "Node runtime startup requested")
        val runtimeDir = try {
            File(AppStorage.root(appContext), "node-runtime").apply {
                if (!exists() && !mkdirs()) throw IllegalStateException("Runtime directory could not be created")
                if (!isDirectory || !canRead() || !canWrite()) throw IllegalStateException("Runtime directory is unavailable")
            }
        } catch (error: Exception) {
            publishStartupFailure("Android/data storage unavailable: ${error.javaClass.simpleName}", onStatus)
            return
        }
        if (!runtimeDir.exists() && !runtimeDir.mkdirs()) {
            publishStartupFailure("Runtime storage could not be initialized", onStatus)
            return
        }
        try {
            AppStorage.migrateDirectory(File(appContext.filesDir, "node-runtime"), runtimeDir)
        } catch (error: Exception) {
            publishStartupFailure("Existing runtime data could not be migrated safely: ${error.javaClass.simpleName}", onStatus)
            return
        }

        val script = File(runtimeDir, "main.js")
        val fcaBundle = File(runtimeDir, "omega-fca.cjs")
        try {
            val scriptBytes = appContext.assets.open("node/main.js").use { it.readBytes() }
            val bundleBytes = appContext.assets.open("node/omega-fca.cjs").use { it.readBytes() }
            try {
                AppStorage.write(appContext, "node-runtime/main.js", scriptBytes)
                AppStorage.write(appContext, "node-runtime/omega-fca.cjs", bundleBytes)
            } finally {
                scriptBytes.fill(0)
                bundleBytes.fill(0)
            }
        } catch (error: Exception) {
            publishStartupFailure("Runtime bootstrap asset missing: ${error.javaClass.simpleName}", onStatus)
            return
        }

        // The Android E2EE engine is provided by the Go Mobile AAR. The legacy
        // Node N-API Signal package is optional and is not bundled on Android.
        try {
            if (!appContext.assets.list("node/node_modules").isNullOrEmpty()) {
                copyAssetTree(appContext, "node/node_modules", File(runtimeDir, "node_modules"))
            }
        } catch (error: Exception) {
            publishStartupFailure("Optional Node modules could not be installed: ${error.javaClass.simpleName}", onStatus)
            return
        }

        val statusFile = File(runtimeDir, "runtime-status.json")
        if (statusFile.exists() && !statusFile.delete()) {
            publishStartupFailure("Previous runtime status could not be cleared", onStatus)
            return
        }

        try {
            ensureLibrariesLoaded()
        } catch (error: Throwable) {
            publishStartupFailure("Native Node.js runtime unavailable: ${error.javaClass.simpleName}", onStatus)
            return
        }

        publish("Starting embedded Node.js runtime…", onStatus)
        Thread({
            var terminalStatus: String
            try {
                val exitCode = startNode(script.absolutePath, runtimeDir.absolutePath)
                Log.w(TAG, "Node.js runtime exited with code $exitCode")
                terminalStatus = "Node.js runtime exited ($exitCode)"
            } catch (error: Throwable) {
                Log.e(TAG, "Embedded Node.js failed to start", error)
                AppDebugLog.record("ERROR", "Runtime", "Embedded Node.js failed: ${error.javaClass.simpleName}: ${error.message ?: "no details"}")
                terminalStatus = "Node.js startup failed: ${error.javaClass.simpleName}"
            } finally {
                // Allow a later service recovery attempt to create a fresh runtime instead of
                // returning the stale "connected" status for a dead native Node thread.
                FcaBridgeClient.reset()
                bridgeVerificationStarted.set(false)
                started.set(false)
            }
            publish(terminalStatus, onStatus)
        }, "omega-node-runtime").apply {
            isDaemon = true
            start()
        }

        val deadline = System.currentTimeMillis() + 20_000
        fun poll() {
            if (statusFile.isFile) {
                try {
                    val json = JSONObject(statusFile.readText())
                    if (json.optString("state") == "error") {
                        publish("Embedded FCA database initialization failed: ${json.optString("message", "unknown error")}", onStatus)
                        return
                    }
                    if (json.optString("state") == "ready") {
                        val version = json.optString("node", "unknown")
                        val mobile = json.optString("mobile", "unknown")
                        val sqlite = json.optBoolean("sqlite", false)
                        val bridgePort = json.optInt("bridgePort", 0)
                        val bridgeToken = json.optString("bridgeToken", "")
                        if (bridgePort !in 1..65535 || bridgeToken.length < 32) {
                            throw IllegalStateException("FCA bridge endpoint was not created")
                        }
                        FcaBridgeClient.configure(bridgePort, bridgeToken)
                        if (bridgeVerificationStarted.compareAndSet(false, true)) {
                            Thread({
                                try {
                                    val health = FcaBridgeClient.call("health", JSONObject(), 5_000)
                                    if (health.optString("state") != "ready") {
                                        throw IllegalStateException("FCA bridge health check failed")
                                    }
                                    val signal = health.optJSONObject("signal")
                                    val signalAvailable = signal?.optBoolean("available", false) == true
                                    val signalStatus = if (signalAvailable) "Node Signal crypto: available" else "Node Signal crypto: disabled (Android E2EE uses the Go bridge)"
                                    val value = "Embedded Node.js $version (mobile $mobile) • SQLite: ${if (sqlite) "available" else "unavailable"} • $signalStatus • FCA bridge connected"
                                    Log.i(TAG, "OMEGA_NODE_RUNTIME_READY $value")
                                    AppDebugLog.record("INFO", "Runtime", "FCA bridge connected; $value")
                                    publish(value, onStatus)
                                } catch (error: Exception) {
                                    Log.e(TAG, "FCA bridge handshake failed", error)
                                    AppDebugLog.record("ERROR", "Runtime", "FCA bridge handshake failed: ${error.javaClass.simpleName}: ${error.message ?: "no details"}")
                                    publish("FCA bridge connection failed: ${error.message ?: error.javaClass.simpleName}", onStatus)
                                }
                            }, "omega-bridge-health").apply { isDaemon = true; start() }
                        }
                        return
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Runtime status is not ready yet", error)
                }
            }
            if (System.currentTimeMillis() < deadline) {
                mainHandler.postDelayed({ poll() }, 400)
            } else {
                publish("Node.js runtime did not report ready within 20 seconds", onStatus)
            }
        }
        mainHandler.postDelayed({ poll() }, 400)
    }

    private fun publish(value: String, callback: (String) -> Unit) {
        lastStatus = value
        mainHandler.post { (statusListener ?: callback).invoke(value) }
    }

    private fun publishStartupFailure(value: String, callback: (String) -> Unit) {
        // Failures before node::Start is entered are safe to retry in this process.
        started.set(false)
        bridgeVerificationStarted.set(false)
        publish(value, callback)
    }
}
