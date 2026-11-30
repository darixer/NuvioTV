package com.nuvio.tv.core.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Access to Formuler's exported ProductService Binder API.
 *
 * Only the ProductService transactions used by MYTVOnline3 are called here:
 * get enabled modes (5), get current mode (6), and set a mode (1).
 * The global save/restore transactions (2-4) are deliberately not used; the
 * player keeps its own per-playback original mode instead.
 */
internal object FormulerAfrController {

    private const val TAG = "FormulerAfr"
    private const val SERVICE_PACKAGE = "tv.formuler.productservice"
    private const val SERVICE_CLASS = "tv.formuler.productservice.ProductService"
    private const val INTERFACE_DESCRIPTOR = "tv.formuler.productservice.IProductService"

    private const val TRANSACTION_SET_VIDEO_OUTPUT = 1
    private const val TRANSACTION_GET_ENABLED_VIDEO_OUTPUTS = 5
    private const val TRANSACTION_GET_CURRENT_VIDEO_OUTPUT = 6

    private const val BIND_TIMEOUT_MS = 3_000L

    internal data class ApplyResult(
        val initialModeName: String,
        val requestedModeName: String?,
        val actualModeName: String,
        val changed: Boolean,
        val displayMode: FormulerAfrModePolicy.OutputMode?
    )

    private val mutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var boundContext: Context? = null
    private var serviceConnection: ServiceConnection? = null
    private var serviceBinder: IBinder? = null

    /** Captured once per player session, never overwritten by subsequent stream switches. */
    private var originalModeName: String? = null

    /** Last mode observed after our own request; used to avoid undoing a manual user change. */
    private var lastAppliedModeName: String? = null

    fun isSupportedDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val device = Build.DEVICE.orEmpty()
        return manufacturer.equals("FORMULER", ignoreCase = true) &&
            (device.startsWith("Z10", ignoreCase = true) ||
                device.startsWith("Z11", ignoreCase = true) ||
                device.equals("FalconPrime", ignoreCase = true))
    }

    /**
     * Applies the cadence policy without ever changing the active HDMI resolution.
     * Returns null when ProductService cannot be reached or its read-only state cannot
     * be obtained. Callers must not fall back to Android Display modes on a Formuler.
     */
    suspend fun applyFrameRate(context: Context, targetFrameRate: Float): ApplyResult? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!isSupportedDevice() || targetFrameRate <= 0f) {
                    return@withLock null
                }

                try {
                    val service = getServiceBinderLocked(context) ?: run {
                        Log.w(TAG, "ProductService bind failed; skipping Formuler AFR")
                        return@withLock null
                    }

                    val currentMode = readCurrentMode(service)?.takeIf { it.isNotBlank() } ?: run {
                        Log.w(TAG, "ProductService returned no current output mode")
                        return@withLock null
                    }

                    if (originalModeName == null) {
                        originalModeName = currentMode
                        Log.d(TAG, "Captured original HDMI output mode: $currentMode")
                    }

                    val enabledModes = readEnabledModes(service)
                    val parsedModes = enabledModes.mapNotNull(FormulerAfrModePolicy::parseOutputMode)
                    val requestedMode = FormulerAfrModePolicy.selectMode(
                        currentMode = currentMode,
                        supportedModes = parsedModes,
                        targetFrameRate = targetFrameRate
                    )

                    if (requestedMode == null) {
                        Log.w(
                            TAG,
                            "No supported AFR cadence for " + targetFrameRate +
                                "fps at current resolution ($currentMode); keeping the existing HDMI mode"
                        )
                    } else if (requestedMode != currentMode) {
                        Log.i(TAG, "Requesting HDMI mode $currentMode -> $requestedMode")
                        setVideoOutput(service, requestedMode)
                    } else {
                        Log.d(TAG, "HDMI output already matches requested cadence: $currentMode")
                    }

                    val actualMode = readCurrentMode(service) ?: currentMode
                    lastAppliedModeName = actualMode
                    if (requestedMode != null && actualMode != requestedMode) {
                        Log.w(TAG, "ProductService reported $actualMode after requesting $requestedMode")
                    }

                    ApplyResult(
                        initialModeName = originalModeName ?: currentMode,
                        requestedModeName = requestedMode,
                        actualModeName = actualMode,
                        changed = actualMode != currentMode,
                        displayMode = FormulerAfrModePolicy.parseOutputMode(actualMode)
                    )
                } catch (cancelled: CancellationException) {
                    // A stream switch cancels only this probe; preserve the original
                    // session mode so a later stream or player exit can still restore it.
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(TAG, "ProductService AFR request failed safely", error)
                    // Keep the per-session original mode even if this Binder call fails.
                    // A later restore can reconnect to ProductService and try again.
                    unbindLocked()
                    null
                }
            }
        }

    /**
     * Restores only if the active HDMI mode is still the mode last applied by this
     * player session. If the user or another app changed it in the meantime, that
     * newer choice is left alone.
     */
    suspend fun restoreOriginalOutput(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val original = originalModeName
                var clearSession = true
                try {
                    if (original == null) return@withLock false

                    val service = getServiceBinderLocked(context) ?: run {
                        Log.w(TAG, "Cannot restore HDMI mode: ProductService is unavailable")
                        return@withLock false
                    }
                    val current = readCurrentMode(service)
                    if (current.isNullOrBlank()) {
                        Log.w(TAG, "Cannot restore HDMI mode: current output is unknown")
                        return@withLock false
                    }

                    if (current == original) {
                        true
                    } else if (current != lastAppliedModeName) {
                        Log.i(
                            TAG,
                            "Not restoring $original because current HDMI mode $current " +
                                "was changed outside this player"
                        )
                        false
                    } else {
                        val enabledModes = readEnabledModes(service)
                        if (original !in enabledModes) {
                            Log.w(TAG, "Original HDMI mode $original is no longer reported as supported")
                            false
                        } else {
                            Log.i(TAG, "Restoring HDMI output $current -> $original")
                            setVideoOutput(service, original)
                            val restored = readCurrentMode(service) == original
                            if (!restored) {
                                Log.w(TAG, "ProductService did not confirm restoration to $original")
                            }
                            restored
                        }
                    }
                } catch (cancelled: CancellationException) {
                    clearSession = false
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(TAG, "ProductService HDMI restore failed safely", error)
                    false
                } finally {
                    if (clearSession) clearSessionLocked()
                }
            }
        }

    /**
     * Compose disposal is synchronous. Schedule the Binder restore/unbind off the UI
     * thread while retaining the same START / START_STOP semantics as the Android path.
     */
    fun finishSessionAsync(context: Context, restoreOutput: Boolean) {
        val appContext = context.applicationContext
        cleanupScope.launch {
            if (restoreOutput) {
                restoreOriginalOutput(appContext)
            } else {
                mutex.withLock { clearSessionLocked() }
            }
        }
    }

    private suspend fun getServiceBinderLocked(context: Context): IBinder? {
        serviceBinder?.takeIf { it.isBinderAlive }?.let { return it }

        unbindLocked()
        val appContext = context.applicationContext
        val connected = CompletableDeferred<IBinder?>()

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (serviceConnection === this) {
                    serviceBinder = service
                }
                connected.complete(service)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (serviceConnection === this) {
                    serviceBinder = null
                }
            }
        }

        val intent = Intent().setComponent(ComponentName(SERVICE_PACKAGE, SERVICE_CLASS))
        val bound = try {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (error: Exception) {
            Log.w(TAG, "Unable to bind to Formuler ProductService", error)
            false
        }

        if (!bound) return null

        boundContext = appContext
        serviceConnection = connection

        val service = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
        if (service == null || !service.isBinderAlive) {
            unbindLocked()
            return null
        }

        serviceBinder = service
        return service
    }

    private fun readCurrentMode(service: IBinder): String? =
        transact(service, TRANSACTION_GET_CURRENT_VIDEO_OUTPUT, {}, { it.readString() })

    private fun readEnabledModes(service: IBinder): List<String> =
        transact(service, TRANSACTION_GET_ENABLED_VIDEO_OUTPUTS, {}) { reply ->
            reply.createStringArray()?.toList().orEmpty()
        }

    private fun setVideoOutput(service: IBinder, modeName: String) {
        transact(service, TRANSACTION_SET_VIDEO_OUTPUT, { data ->
            data.writeString(modeName)
        }) {
            Unit
        }
    }

    private inline fun <T> transact(
        service: IBinder,
        transactionCode: Int,
        writeArguments: (Parcel) -> Unit,
        readResult: (Parcel) -> T
    ): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(INTERFACE_DESCRIPTOR)
            writeArguments(data)
            if (!service.transact(transactionCode, data, reply, 0)) {
                throw IllegalStateException("ProductService rejected Binder transaction $transactionCode")
            }
            reply.readException()
            return readResult(reply)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun clearSessionLocked() {
        originalModeName = null
        lastAppliedModeName = null
        unbindLocked()
    }

    private fun unbindLocked() {
        val oldConnection = serviceConnection
        val oldContext = boundContext
        serviceConnection = null
        boundContext = null
        serviceBinder = null
        if (oldConnection != null && oldContext != null) {
            runCatching { oldContext.unbindService(oldConnection) }
        }
    }
}
