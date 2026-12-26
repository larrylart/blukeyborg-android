////////////////////////////////////////////////////////////////////
// BleHub v2.0.1
// Created by: Larry Lart
//
// High-level BLE + micro-TLS hub for the Blue Keyboard dongle.
//
//  - Own a singleton BluetoothDeviceManager and app Context
//  - Auto-connect to the preferred dongle on app start
//  - Manage provisioning (APPKEY) and secure session (MTLS)
//  - Hide all binary framing (B0/B1/B2, B3, D0/D1, C0/C1/C2, etc.)
//  - Expose simple methods to:
//      * connect from Settings (with UI prompts)
//      * send passwords / strings
//      * query / set layout
//      * reset dongle to defaults
//
// NOTE: This file is tightly coupled to the Blue Keyboard firmware
// protocol. If the protocol changes, most adjustments happen here.
////////////////////////////////////////////////////////////////////
package com.blu.blukeyborg

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java.util.UUID
import com.blu.blukeyborg.PreferencesUtil
import android.os.SystemClock
import kotlin.math.min
import com.blu.blukeyborg.BleAppSec
import com.blu.blukeyborg.BtDevice

import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothAdapter
import com.blu.blukeyborg.BuildConfig
import android.util.Log

// Tag + guarded logging helpers.
// Only emit logs in debug builds to avoid leaking protocol details
// or passwords in production. LOG_ENABLED is guarded by BuildConfig.DEBUG.
private const val TAG = "BleHub"
// Only log in debug builds
private val LOG_ENABLED = BuildConfig.DEBUG

private fun logd(msg: String) {
    if (LOG_ENABLED) Log.d(TAG, msg)
}

private fun loge(msg: String, tr: Throwable? = null) {
    if (LOG_ENABLED) {
        if (tr != null) Log.e(TAG, msg, tr) else Log.e(TAG, msg)
    }
}

typealias SetupProgress = (BleHub.SetupStage, BleHub.StageState, String?) -> Unit

// Micro-TLS (MTLS) client state for the active session.
//
//  sid     : 32-bit session id negotiated during B0/B1/B2.
//  sessKey : 32-byte session key derived via ECDH + HKDF.
//  seqOut  : 16-bit client sequence counter for B3 frames.
private data class MtlsState(
    var sid: Int = 0,
    var sessKey: ByteArray? = null,

    // derived keys (match dongle: ENC/MAC/IVK)
    var kEnc: ByteArray? = null,
    var kMac: ByteArray? = null,
    var kIv:  ByteArray? = null,

    // B3 counters
    var seqOut: Int = 0,   // client->dongle
    var seqIn:  Int = 0    // dongle->client (replay protection)
)

private var mtls: MtlsState? = null

// Convenience hex helpers for logging and debug tooling.
private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
private fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "hex len" }
    return ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }
}

////////////////////////////////////////////////////////////////////
// appCtx  : global Application context (set via BleHub.init()).
// _connected : LiveData to expose "secure session is ready" to the UI.
// SERVICE_UUID / CHAR_UUID / RX_UUID : Nordic UART-style service/char UUIDs used by the dongle firmware.
////////////////////////////////////////////////////////////////////
object BleHub 
{
    private lateinit var appCtx: Context
    private val _connected = MutableLiveData(false)
    val connected: LiveData<Boolean> = _connected

	// Idle disconnect timer (shared across UI + AIDL calls) - set at 5m/adjust or make configurable
	private const val IDLE_DISCONNECT_MS = 5 * 60 * 1000L

	// Text bytes per D0 frame. Framing adds 26 bytes, and Android 13+ refuses
	// characteristic writes above 512; 150 also fits one ATT write at the MTU we request (185).
	private const val MAX_STRING_CHUNK_BYTES = 150
	// Room for a reconnect, handshake and write on top of the reply timeout
	private const val SEND_WATCHDOG_EXTRA_MS = 20_000L
	private val longSendInProgress = java.util.concurrent.atomic.AtomicBoolean(false)
	private val idleHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
	private var idleDisconnectArmed = false

	// avoid auto reconnect when disconnecting
	@Volatile private var suppressAutoConnectUntilMs: Long = 0L

	fun suppressAutoConnectFor(ms: Long) {
		suppressAutoConnectUntilMs = android.os.SystemClock.elapsedRealtime() + ms
	}

	// True when GATT link is connected (transport). This is NOT "secure MTLS ready".
	val bleConnected = MutableLiveData(false)
	private fun setBleUp(isUp: Boolean) {
		bleConnected.postValue(isUp)

		if (isUp) {
			bumpIdleTimer()
		} else {
			// setTarget(null)  - move to disconnect
			// BLE transport is down => secure session is invalid
			_connected.postValue(false)
			mtls = null
			fastKeysSessionEnabled = false
		}
	}
	
	// Tracks whether BleHub is currently running a heavy connect/handshake flow,
	// e.g. autoConnectFromPrefs() or connectAndEstablishSecure().
	//@Volatile
	//private var connectInProgress: Boolean = false
	private val _connectInProgressLive = MutableLiveData(false)
	val connectInProgressLive: LiveData<Boolean> = _connectInProgressLive

	@Volatile
	private var connectInProgress: Boolean = false
		set(value) {
			field = value
			_connectInProgressLive.postValue(value)
		}

	// used to get the real connection stage in setup
	enum class SetupStage {
		GATT_CONNECT,
		NOTIFICATIONS_READY,
		PAIRING,
		WAIT_B0,
		PROVISION_APPKEY,
		MTLS_HANDSHAKE,
		FETCH_LAYOUT
	}

	enum class StageState { START, OK, FAIL, INFO }

	// Helper for user-facing operations: if a connect/handshake is already in
	// progress, short-circuit with a clear error and avoid starting a new one.
	private inline fun failIfConnecting(
		crossinline onResult: (Boolean, String?) -> Unit
	): Boolean {
		if (connectInProgress) {
			onResult(false, "Connecting to dongle, please wait…")
			return true
		}
		return false
	}

    // Tracks whether the current BLE/MTLS session has "fast keys" enabled
    // on the dongle (raw key tap mode). Resets on disconnect/handshake loss.
    private var fastKeysSessionEnabled: Boolean = false

    fun isFastKeysEnabled(): Boolean = fastKeysSessionEnabled

    // (NUS) Nordic UART defaults 
    val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    val CHAR_UUID:    UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
	val RX_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")

	// Lazily create and cache a single BluetoothDeviceManager instance.
	//
	// NOTE: We guard access with a lock because this object can be touched
	// from different threads (startup vs. Settings UI vs. background flows).
	private val mgrLock = Any()
	private var mgr: BluetoothDeviceManager? = null
	private var mgrTransportObserverAttached = false

	private fun ensureMgr(): BluetoothDeviceManager =
		synchronized(mgrLock) {
			mgr ?: BluetoothDeviceManager(appCtx).also { created ->
				mgr = created

				// IMPORTANT: mirror true GATT transport state (STATE_CONNECTED/STATE_DISCONNECTED)
				if (!mgrTransportObserverAttached) {
					mgrTransportObserverAttached = true
					created.bleConnected.observeForever { isUp ->
						setBleUp(isUp == true)
					}
				}
			}
		}

    // Live list of BLE devices (bonded ∪ scanned). Currently unfiltered 
	// - todo implement manufacturer data in firmware for easy filtering
    val devicesLive: LiveData<List<BtDevice>>
        get() = ensureMgr().devices

    // Start/stop continuous scanning for the Devices screen.
    fun startDeviceScan() {
        ensureMgr().start()
    }

    fun stopDeviceScan() {
        ensureMgr().stop()
    }

    // Current target address used by BleHub when deciding which device
    // to connect/send to. Useful for showing connection state in the
    // Devices screen.
    private var currentAddress: String? = null
	
	// Live target address (so DevicesFragment can repaint LEDs immediately)
	private val _currentTarget = MutableLiveData<String?>(null)
	val currentTarget: LiveData<String?> = _currentTarget

	fun getCurrentTargetAddress(): String? = currentAddress
	
	// Initialize BleHub with application Context.
	// MUST be called once from App.onCreate() before any other API is used.
    fun init(context: Context) {
        if (!::appCtx.isInitialized) appCtx = context.applicationContext
		
		// ensureMgr() already attaches the transport observer once (guarded)
		ensureMgr()		
		// Mirror true GATT transport state from BluetoothDeviceManager
		//ensureMgr().bleConnected.observeForever { isUp ->
		//	setBleUp(isUp)
		//}		
    }
	
	// Optional "current target" override used by writePassword() when the
	// app wants to direct traffic to a specific device instead of the
	// one stored in Preferences.	
	fun setTarget(address: String?) {
		currentAddress = address
		_currentTarget.postValue(address)
	}

	//////////////////////////////////////////////////////////////////
	// Auto-connect helper used by app startup.
	//
	// Called with:
	//   useExternal : "Use external keyboard device" toggle state.
	//   address     : preferred dongle MAC (may be null).
	//
	// Behaviour:
	//  - If Settings UI is open (passwordPrompt != null), DO NOTHING.
	//    This avoids racing against the user while they configure things.
	//  - If external output is disabled or no address is configured,
	//    callback with a descriptive error.
	//  - Otherwise, run a short "connect + handshake" sequence WITHOUT
	//    prompting for a password. Failures here can auto-disable the toggle.
	//////////////////////////////////////////////////////////////////
    fun autoConnectIfEnabled(
        useExternal: Boolean,
        address: String?,
        onReady: ((Boolean, String?) -> Unit)? = null
    ) 
	{
		// NOTE: passwordPrompt may be set by the foreground UI
				
		setTarget(address)
        if (!useExternal || address.isNullOrBlank()) {
            onReady?.invoke(false, "Output device not enabled or not selected")
            return
        }
		
		// Startup policy: 1s timeout, 3 attempts, NO password prompt here
		connectAndFetchLayoutSimple(
			timeoutMs = 3500L,
			retries = 3,
			allowPrompt = false
		) { ok, err ->
			// If connect failed for whatever reason at startup, the per-case logic
			// below will already disable the toggle (we also return the error up).
			onReady?.invoke(ok, err)
		}
	
    }
	
	////////////////////////////////////////////////////////////////////
	// Foreground auto-connect: try preferred device first, then other bonded+provisioned dongles. No UI prompts.
	////////////////////////////////////////////////////////////////////
	fun autoConnectFromPrefs(onReady: ((Boolean, String?) -> Unit)? = null) 
	{
		val useExt = PreferencesUtil.useExternalKeyboardDevice(appCtx)
		val wasErrorOff = PreferencesUtil.wasOutputDeviceDisabledByError(appCtx)

		// check if auto connect is disabled - usually by a requested disconnect
		val now = android.os.SystemClock.elapsedRealtime()
		if (now < suppressAutoConnectUntilMs) {
			onReady?.invoke(false, "Auto-connect suppressed")
			return
		}

		fun autoDone(ok: Boolean, msg: String?) {
			connectInProgress = false
			onReady?.invoke(ok, msg)
		}

		// If toggle is OFF and it was NOT auto-disabled by an error, respect user choice.
		if (!useExt && !wasErrorOff) {
			autoDone(false, "Output device disabled in settings")
			return
		}

		// NOTE: passwordPrompt may be set by the foreground UI

		val primary = PreferencesUtil.getOutputDeviceId(appCtx)

		val baseCandidates = LinkedHashSet<String>().apply {
			if (!primary.isNullOrBlank()) add(primary)
			// add all other bonded devices that already have an APPKEY
			bondedProvisionedAddresses().forEach { add(it) }
		}.toList()

		if (baseCandidates.isEmpty()) {
			logd("AUTO: no provisioned candidates (primary=$primary)")
			autoDone(false, "No provisioned dongles found")
			return
		}

		// From this point on we are in an async connect/handshake flow.
		connectInProgress = true

		// - Try primary first (if present in baseCandidates) with 3.5s connect timeout.
		// - Then try all other candidates in the list in order, also via connect().
		// - Only after ALL fail do we disable auto-connect.
		val it = baseCandidates.iterator()

		fun tryNext() {
			if (!it.hasNext()) {
				// Nothing worked 
				logd("AUTO: all candidates failed")
				//disableAutoConnect("No provisioned dongle is reachable.")
				autoDone(false, "No dongle reachable")
				return
			}

			val addr = it.next()
			val isPrimary = !primary.isNullOrBlank() && addr.equals(primary, ignoreCase = true)

			// Connect timeout for this auto-connect flow:
			//  - Similar to autoConnectForServices but using 3.5s instead of 1.5s.
			val connectTimeoutMs = 3500L

			// Handshake/banner timeout and retries:
			//  - Keep existing semantics - primary slightly more "privileged".
			val bannerTimeoutMs = if (isPrimary) 5000L else 4000L
			val retries = if (isPrimary) 1 else 2

			logd("AUTO: trying dongle $addr (isPrimary=$isPrimary, connectTimeoutMs=$connectTimeoutMs)")

			// Make sure previous connection (if any) is fully dropped before next attempt
			try { ensureMgr().disconnect() } catch (_: Throwable) {}

			var used = false

			connectAndFetchLayoutSimpleTo(
				address = addr,
				timeoutMs = bannerTimeoutMs,
				retries = retries,
				allowPrompt = false,          // no UI at startup
				suppressAutoDisable = true,   // do NOT kill autoconnect per-device
				connectTimeoutMs = connectTimeoutMs
			) { ok, err ->
				// Guard: ignore any second/late callback for this candidate
				if (used) {
					logd("AUTO: second callback for $addr ignored (ok=$ok err=$err)")
					return@connectAndFetchLayoutSimpleTo
				}
				used = true

				if (ok) {
					logd("AUTO: connected successfully to $addr – making it active")

					// Update prefs & current target
					PreferencesUtil.setOutputDeviceId(appCtx, addr)
					setTarget(addr)

					// Try to store a friendly name if we can see it
					try {
						val btMgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
						val adapter = btMgr?.adapter
						val devName = adapter?.getRemoteDevice(addr)?.name
						if (!devName.isNullOrBlank()) {
							PreferencesUtil.setOutputDeviceName(appCtx, devName)
						}
					} catch (_: Throwable) {
						// ignore – name is only cosmetic
					}

					// Keep the toggle ON on success
					PreferencesUtil.setUseExternalKeyboardDevice(appCtx, true)
					// also clear any "disabled by error" flag
					PreferencesUtil.setOutputDeviceDisabledByError(appCtx, false)

					autoDone(true, null)
				} else {
					logd("AUTO: dongle $addr failed: ${err ?: "unknown"} – trying next")
					tryNext()
				}
			}
		}

		// Kick off sequential connect-based attempts 
		tryNext()
	}

	////////////////////////////////////////////////////////////////////
	// Auto-connect helper intended for background/service usage (AIDL, plugin, etc).
	//
	// - Just loops through provisioned/bonded candidates (primary first)
	// - Fast connect attempt per device (default 1500ms connect timeout)
	// - If it connects to a different device than the current preference, it updates prefs
	// - On total failure: behaves like "connect selected device" (toast/message + onReady false)
	////////////////////////////////////////////////////////////////////
	fun autoConnectForServices(
		onReady: ((Boolean, String?) -> Unit)? = null,
		perDeviceConnectTimeoutMs: Long = 1500L,
		perDeviceHandshakeTimeoutMs: Long = 5000L,   // <-- IMPORTANT: was 2500, too short often
		retries: Int = 0
	) {
		val useExt = PreferencesUtil.useExternalKeyboardDevice(appCtx)
		val wasErrorOff = PreferencesUtil.wasOutputDeviceDisabledByError(appCtx)

		// Respect suppression (e.g., user-requested disconnect)
		val now = android.os.SystemClock.elapsedRealtime()
		if (now < suppressAutoConnectUntilMs) {
			onReady?.invoke(false, "Auto-connect suppressed")
			return
		}

		// Respect user choice if toggle OFF (and not auto-disabled by error)
		if (!useExt && !wasErrorOff) {
			onReady?.invoke(false, "Output device disabled in settings")
			return
		}

		// NOTE: passwordPrompt may be set by the foreground UI. do not suppress auto-connect because of it.

		val primary = PreferencesUtil.getOutputDeviceId(appCtx)

		// Candidates: primary first, then other bonded devices that have an APPKEY
		val candidates = LinkedHashSet<String>().apply {
			if (!primary.isNullOrBlank()) add(primary)
			bondedProvisionedAddresses().forEach { add(it) }
		}.toList()

		if (candidates.isEmpty()) {
			logd("AUTO-SVC: no provisioned candidates (primary=$primary)")
			onReady?.invoke(false, "No provisioned dongles found")
			return
		}

		// Own connectInProgress for the whole loop (important!)
		if (connectInProgress) {
			onReady?.invoke(false, "Connecting to dongle, please wait…")
			return
		}
		connectInProgress = true

		fun done(ok: Boolean, msg: String?) {
			connectInProgress = false
			onReady?.invoke(ok, msg)
		}

		val it = candidates.iterator()

		fun tryNext() {
			if (!it.hasNext()) {
				val msg = "No provisioned dongle is reachable."
				logd("AUTO-SVC: all candidates failed ($msg)")
				toast(msg)
				done(false, msg)
				return
			}

			val addr = it.next()
			logd("AUTO-SVC: trying $addr (fast)")

			// Ensure clean state before each attempt
			try { ensureMgr().disconnect() } catch (_: Throwable) {}

			connectAndEstablishSecureTo(
				address = addr,
				connectTimeoutMs = perDeviceConnectTimeoutMs,
				b0TimeoutMs = perDeviceHandshakeTimeoutMs,
				retries = retries,
				manageConnectInProgress = false // <-- IMPORTANT: outer loop owns connectInProgress
			) { ok, err ->

				if (ok) {
					// Persist this as the selected device if it differs
					val prev = PreferencesUtil.getOutputDeviceId(appCtx)
					if (!addr.equals(prev, ignoreCase = true)) {
						PreferencesUtil.setOutputDeviceId(appCtx, addr)
					}
					setTarget(addr)

					// Optional: cache device name (cosmetic)
					try {
						val btMgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
						val adapter = btMgr?.adapter
						val devName = adapter?.getRemoteDevice(addr)?.name
						if (!devName.isNullOrBlank()) PreferencesUtil.setOutputDeviceName(appCtx, devName)
					} catch (_: Throwable) {}

					// Keep toggle ON on success
					PreferencesUtil.setUseExternalKeyboardDevice(appCtx, true)
					PreferencesUtil.setOutputDeviceDisabledByError(appCtx, false)

					done(true, null)
				} else {
					logd("AUTO-SVC: $addr failed: ${err ?: "unknown"} — trying next")
					tryNext()
				}
			}
		}

		tryNext()
	}


	////////////////////////////////////////////////////////////////////
	// Enumerate bonded BT devices and filter to those that already have
	// an APPKEY in BleAppSec.
	//
	// Used at startup to build the candidate list of "provisioned dongles"
	// that we are allowed to auto-connect to silently.
	////////////////////////////////////////////////////////////////////
    private fun bondedProvisionedAddresses(): List<String> {
        val btMgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: run {
                logd("AUTO: no BluetoothManager from appCtx")
                return emptyList()
            }
        val adapter: BluetoothAdapter = btMgr.adapter ?: run {
            logd("AUTO: no BluetoothAdapter (BT off?)")
            return emptyList()
        }

        return try {
            val bonded = adapter.bondedDevices ?: emptySet()
            if (bonded.isEmpty()) {
                logd("AUTO: no bonded devices at all")
                return emptyList()
            }

            val out = bonded.mapNotNull { dev ->
                val addr = dev.address ?: return@mapNotNull null
                val hasKey = BleAppSec.getKey(appCtx, addr) != null
                logd("AUTO: bonded device $addr name='${dev.name}' hasKey=$hasKey")
                if (hasKey) addr else null
            }.distinct()

            logd("AUTO: bondedProvisionedAddresses -> ${out.joinToString()}")
            out
        } catch (ex: SecurityException) {
            logd("AUTO: SecurityException while reading bonded devices: ${ex.message}")
            emptyList()
        }
    }
	
	////////////////////////////////////////////////////////////////////	
	// Public "simple connect" wrapper used by:
	//
	//  - Settings > Output device (manual connect/verify)
	//  - connectFromSettings()
	//  - some internal flows that want a one-shot connect.
	//
	// It:
	//   1) Connects to the selected device from prefs.
	//   2) Ensures notifications are enabled.
	//   3) Waits for a B0 frame (provisioned).
	//   4) For B0 => run binary handshake (MTLS).
	//      For plaintext => start provisioning flow if allowed.
	////////////////////////////////////////////////////////////////////
    fun connectAndFetchLayoutSimple(
        timeoutMs: Long = 3500L,
        retries: Int = 2,
        allowPrompt: Boolean = false,
		onProgress: SetupProgress? = null,
        onDone: ((Boolean, String?) -> Unit)? = null
    ) {
        val addr = PreferencesUtil.getOutputDeviceId(appCtx)
        if (addr.isNullOrBlank()) { onDone?.invoke(false, "No device selected"); return }
		
		val transportTimeoutMs = if (timeoutMs < 8000L) 8000L else (timeoutMs + 1500L)
		
        connectAndFetchLayoutSimpleTo(
            address = addr,
            timeoutMs = timeoutMs,
            retries = retries,
            allowPrompt = allowPrompt,
            suppressAutoDisable = false,
			
			//connectTimeoutMs = null,      // no watchdog for the manual coonnect path
			connectTimeoutMs = transportTimeoutMs, // we need some timeout here 
			
			fetchLayout = true,
			onProgress = onProgress,
            onDone = onDone
        )
    }

	////////////////////////////////////////////////////////////////////
	// Core "connect + detect + handshake" engine.
	//
	// address          : target MAC address.
	// timeoutMs        : total wait for banner/B0.
	// retries          : how many times to retry the entire connection.
	// allowPrompt      : whether we are allowed to show password UI.
	// suppressAutoDisable:
	//   - false => may flip off autoconnect on repeated failures.
	//   - true  => respect "auto-connect enabled" even if this device fails.
	//
	// Flow per attempt:
	//   1) Connect via BluetoothDeviceManager.connect().
	//   2) Ensure CCCD/notifications are ON.
	//   3) waitForInfoBannerOrB0():
	//        - B0  => doBinaryHandshakeFromB0()
	//        - plain => clear any stale APPKEY and optionally run
	//                  provisioning + reconnect.
	//        - timeout => retry or fail.
	//
	//////////////////////////////////////////////////////////////////// 
	private fun connectAndFetchLayoutSimpleTo(
		address: String,
		timeoutMs: Long,
		retries: Int,
		allowPrompt: Boolean,
		suppressAutoDisable: Boolean,
		connectTimeoutMs: Long? = null,
		fetchLayout: Boolean = true,
		onProgress: SetupProgress? = null,
		onDone: ((Boolean, String?) -> Unit)?
	) {
		fun failHard(msg: String?): Unit {
			// HARD cleanup so caller can retry from a clean slate.
			try { ensureMgr().stopNotificationStream() } catch (_: Throwable) {}
			try { ensureMgr().disconnect() } catch (_: Throwable) {}
			setBleUp(false)              // clears MTLS + fastKeys + _connected + target
			onDone?.invoke(false, msg)
		}

		fun attempt(left: Int) {
			logd("CONNECT: attempt left=$left to $address (connectTimeoutMs=$connectTimeoutMs)")

			onProgress?.invoke(SetupStage.GATT_CONNECT, StageState.START, "Connecting (GATT)")

			// Always start each attempt from a clean transport+stream state.
			try { ensureMgr().stopNotificationStream() } catch (_: Throwable) {}
			try { ensureMgr().disconnect() } catch (_: Throwable) {}
			setBleUp(false)
			setTarget(address)

			// If bonding is currently in progress, delay a bit to avoid racing pairing UI.
			val bondState = try {
				val btMgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
				val adapter = btMgr?.adapter
				val device = adapter?.getRemoteDevice(address)
				device?.bondState ?: android.bluetooth.BluetoothDevice.BOND_NONE
			} catch (_: Throwable) {
				android.bluetooth.BluetoothDevice.BOND_NONE
			}

			if (bondState == android.bluetooth.BluetoothDevice.BOND_BONDING) {
				logd("CONNECT: bonding in progress; delaying connect attempt 700ms")
				mainHandler.postDelayed({ attempt(left) }, 700L)
				return
			}

			ensureMgr().connect(address, connectTimeoutMs) { ok, err ->
				logd("CONNECT: connect() callback for $address ok=$ok err=$err")

				if (!ok) {
					if (left > 0) {
						logd("CONNECT: transport failed, retrying (left=${left - 1}) err=$err")
						attempt(left - 1)
					} else {
						if (!allowPrompt && !suppressAutoDisable) {
							disableAutoConnect("Output device is not responding.")
						}
						// Terminal transport fail => hard cleanup
						failHard(err)
					}
					return@connect
				}

				logd("CONNECT: GATT OK for $address, enabling notifications…")
				onProgress?.invoke(SetupStage.NOTIFICATIONS_READY, StageState.START, "Preparing GATT (services/notify)")

				ensureNotificationsEnabled(address) { _, _ ->
					onProgress?.invoke(SetupStage.NOTIFICATIONS_READY, StageState.OK, "Notifications ready")

					val hasAppKey = BleAppSec.getKey(appCtx, address) != null
					val b0Timeout = if (hasAppKey) 5000L else timeoutMs

					////////////////////////
					// Pairing progress: observe system bonding without blocking the connect/handshake path.
					val dev = try {
						val btMgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
						btMgr?.adapter?.getRemoteDevice(address)
					} catch (_: Throwable) { null }

					val initialBond = try { dev?.bondState } catch (_: Throwable) { null }

					when (initialBond) {
						android.bluetooth.BluetoothDevice.BOND_BONDED -> {
							onProgress?.invoke(SetupStage.PAIRING, StageState.OK, "Paired")
						}
						android.bluetooth.BluetoothDevice.BOND_BONDING -> {
							onProgress?.invoke(SetupStage.PAIRING, StageState.START, "Pairing…")
						}
						else -> {
							onProgress?.invoke(SetupStage.PAIRING, StageState.INFO, "Not paired (may prompt)")
						}
					}

					ensureMgr().awaitBonded(address, timeoutMs = 5000L) { bonded ->
						if (bonded) {
							onProgress?.invoke(SetupStage.PAIRING, StageState.OK, "Paired")
						} else {
							if (initialBond == android.bluetooth.BluetoothDevice.BOND_BONDING) {
								onProgress?.invoke(SetupStage.PAIRING, StageState.INFO, "Pairing not completed")
							}
						}
					}
					////////////////////////

					onProgress?.invoke(SetupStage.WAIT_B0, StageState.START, "Waiting for B0")

					waitForB0(totalTimeoutMs = b0Timeout) { b0 ->
						if (b0 == null) {
							if (left > 0) {
								// Retry: drop and try again
								try { ensureMgr().disconnect() } catch (_: Throwable) {}
								setBleUp(false)
								attempt(left - 1)
							} else {
								onProgress?.invoke(SetupStage.WAIT_B0, StageState.FAIL, "No B0")
								// Terminal no-B0 => hard cleanup
								failHard("No B0")
							}
							return@waitForB0
						}

						onProgress?.invoke(SetupStage.WAIT_B0, StageState.OK, "B0 received")

						val keyNow = BleAppSec.getKey(appCtx, address)
						if (keyNow == null) {
							// No local APPKEY => provisioning path
							if (!allowPrompt) {
								if (!suppressAutoDisable) {
									disableAutoConnect("No APPKEY for this device (provisioning required).")
								}
								// Terminal missing key (no prompt allowed) => hard cleanup
								failHard("APPKEY missing")
								return@waitForB0
							}

							logd("CONNECT: no local APPKEY – provisioning from Settings…")
							onProgress?.invoke(SetupStage.PROVISION_APPKEY, StageState.START, "Provisioning (password)")

							requestAndStoreAppKeyWithPrompt(address, forcePrompt = true) { okKey, errKey ->
								if (!okKey) {
									onProgress?.invoke(
										SetupStage.PROVISION_APPKEY,
										StageState.FAIL,
										errKey ?: "Provisioning failed"
									)
									// Terminal provisioning fail => hard cleanup
									failHard(errKey ?: "APPKEY provisioning failed")
									return@requestAndStoreAppKeyWithPrompt
								}

								onProgress?.invoke(SetupStage.PROVISION_APPKEY, StageState.OK, "Provisioned")

								// After provisioning, reconnect and redo B0/B1/B2
								reconnectExpectingB0AndHandshake(onProgress = onProgress) { okH2, errH2 ->
									if (!okH2) {
										// Terminal reconnect/handshake fail => hard cleanup
										failHard(errH2 ?: "Handshake failed after provisioning")
									} else {
										_connected.postValue(true)
										onDone?.invoke(true, null)
									}
								}
							}
							return@waitForB0
						}

						// Have a key => handshake from this B0
						logd("CONNECT: got B0 - binary handshake")
						onProgress?.invoke(SetupStage.MTLS_HANDSHAKE, StageState.START, "Secure handshake (MTLS)")

						doBinaryHandshakeFromB0(address, b0) { okH, errH ->
							_connected.postValue(okH)

							if (okH) {
								onProgress?.invoke(SetupStage.MTLS_HANDSHAKE, StageState.OK, "Handshake OK")
								onSecureSessionReady(address, fetchLayout, onProgress, onDone)
								return@doBinaryHandshakeFromB0
							}

							// BADMAC => clear key, reprovision, reconnect, handshake again
							if (allowPrompt && (errH?.contains("BADMAC") == true)) {
								logd("CONNECT: handshake BADMAC – clearing cached APPKEY and re-provisioning…")
								BleAppSec.clearKey(appCtx, address)

								requestAndStoreAppKeyWithPrompt(address, forcePrompt = true) { okKey, errKey ->
									if (!okKey) {
										// Terminal reprovision fail => hard cleanup
										failHard(errKey ?: "APPKEY failed after BADMAC")
										return@requestAndStoreAppKeyWithPrompt
									}
									reconnectExpectingB0AndHandshake(onProgress = onProgress) { okH2, errH2 ->
										if (!okH2) {
											failHard(errH2 ?: "Handshake failed after BADMAC reprovision")
										} else {
											_connected.postValue(true)
											onDone?.invoke(true, null)
										}
									}
								}
								return@doBinaryHandshakeFromB0
							}

							// propagate other errors (terminal)
							onProgress?.invoke(SetupStage.MTLS_HANDSHAKE, StageState.FAIL, errH ?: "Handshake failed")
							failHard(errH ?: "Handshake failed")
						}
					}
				}
			}
		}

		attempt(retries)
	}

	//////////////////////////////////////////////////////////////////// 
	// Fast connect path for services/plugins:
	// - Connect (with connectTimeoutMs)
	// - Wait for B0
	// - Require APPKEY (no UI prompts)
	// - Do MTLS handshake
	// - DOES NOT call GET_INFO / getLayout
	//////////////////////////////////////////////////////////////////// 
	private fun connectAndEstablishSecureTo(
		address: String,
		connectTimeoutMs: Long? = 1500L,
		b0TimeoutMs: Long = 5000L,
		retries: Int = 0,

		// If true: function uses connectInProgress guard itself.
		// If false: caller owns connectInProgress (e.g., autoConnectForServices loop).
		manageConnectInProgress: Boolean = true,

		onDone: ((Boolean, String?) -> Unit)? = null
	) {
		if (address.isBlank()) {
			onDone?.invoke(false, "No device")
			return
		}

		if (manageConnectInProgress) {
			if (connectInProgress) {
				onDone?.invoke(false, "Connecting to dongle, please wait…")
				return
			}
			connectInProgress = true
		}

		fun done(ok: Boolean, msg: String?) {
			if (manageConnectInProgress) connectInProgress = false
			onDone?.invoke(ok, msg)
		}

		// Pin traffic to this MAC for the duration of the attempt (multi-dongle safe)
		setTarget(address)

		// If we’re already secure AND targeting the same device, fast return
		if (_connected.value == true && (currentAddress?.equals(address, ignoreCase = true) == true)) {
			done(true, null)
			return
		}

		// Service path: no prompt => must already have APPKEY
		val hasKey = BleAppSec.getKey(appCtx, address) != null
		if (!hasKey) {
			done(false, "APPKEY missing")
			return
		}

		// Reset MTLS state for this attempt
		mtls = null

		fun attempt(left: Int) {
			logd("CONNECT-FAST: attempt left=$left to $address (connectTimeoutMs=$connectTimeoutMs b0TimeoutMs=$b0TimeoutMs)")

			// Ensure clean transport state
			try { ensureMgr().disconnect() } catch (_: Throwable) {}

			// setBleUp(false) clears target via setTarget(null) re-apply target immediately after.
			setBleUp(false)
			setTarget(address)

			// If bonding is currently in progress, delay a bit to avoid racing pairing UI.
			val bondState = try {
				val btMgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
				val adapter = btMgr?.adapter
				val device = adapter?.getRemoteDevice(address)
				device?.bondState ?: android.bluetooth.BluetoothDevice.BOND_NONE
			} catch (_: Throwable) {
				android.bluetooth.BluetoothDevice.BOND_NONE
			}

			if (bondState == android.bluetooth.BluetoothDevice.BOND_BONDING) {
				logd("CONNECT-FAST: bonding in progress; delaying connect attempt 700ms")
				mainHandler.postDelayed({ attempt(left) }, 700L)
				return
			}

			ensureMgr().connect(address, connectTimeoutMs) { ok, err ->
				logd("CONNECT-FAST: connect() callback ok=$ok err=$err")

				if (!ok) {
					if (left > 0) {
						attempt(left - 1)
					} else {
						done(false, err ?: "Connect failed")
					}
					return@connect
				}

				setBleUp(true)

				// Ensure CCCD/notifications are ready 
				ensureNotificationsEnabled(address) { _, _ ->

					waitForB0(totalTimeoutMs = b0TimeoutMs) { b0 ->
						if (b0 == null) {
							logd("CONNECT-FAST: No B0 within timeout")
							if (left > 0) {
								attempt(left - 1)
							} else {
								done(false, "No B0")
							}
							return@waitForB0
						}

						doBinaryHandshakeFromB0(address, b0) { okH, errH ->
							_connected.postValue(okH)
							if (okH) {
								done(true, null)
							} else {
								logd("CONNECT-FAST: Handshake failed err=$errH")
								if (left > 0) attempt(left - 1) else done(false, errH ?: "Handshake failed")
							}
						}
					}
				}
			}
		}

		attempt(retries)
	}

	////////////////////////////////////////////////////////////////////
	private val idleDisconnectRunnable = Runnable {
		val isTransportUp = (bleConnected.value == true)
		val isSecureUp = (_connected.value == true)

		if (isTransportUp || isSecureUp) {
			logd("IDLE: disconnecting after ${IDLE_DISCONNECT_MS}ms idle")
			// IMPORTANT: do NOT suppress autoconnect here; idle drop is normal
			disconnect(suppressMs = 0L)
		}
		idleDisconnectArmed = false
	}

	// Call this whenever you do "real work" (send / handshake / info / layout)
	private fun bumpIdleTimer() {
		idleHandler.removeCallbacks(idleDisconnectRunnable)
		idleHandler.postDelayed(idleDisconnectRunnable, IDLE_DISCONNECT_MS)
		idleDisconnectArmed = true
	}

	// Call this when you explicitly disconnect / want to stop timer
	private fun cancelIdleTimer() {
		idleHandler.removeCallbacks(idleDisconnectRunnable)
		idleDisconnectArmed = false
	}

	////////////////////////////////////////////////////////////////////
	fun disconnect(suppressMs: Long = 0L) {
		cancelIdleTimer()
		 
		// IMPORTANT: a user-driven disconnect/reset must unblock future connects
		// need to check this again - make sense to have it here but need to double check if this is not breaking the disconnect in progress? or race condition with connect 
		connectInProgress = false
	
		// Only suppress auto-connect when explicitly requested (plugin case)
		if (suppressMs > 0) {
			suppressAutoConnectFor(suppressMs)
		}

		setTarget(null)
		ensureMgr().disconnect()
		setBleUp(false)
	}	
	
	fun disconnectFromPlugin() {
		// This is the ONLY place we want the 4s suppression
		disconnect(suppressMs = 4000L)
	}	
	
	fun clearAutoConnectSuppress() {
		suppressAutoConnectUntilMs = 0L
	}
	
	////////////////////////////////////////////////////////////////////
	// Binary framing:
	//   [OP u8][LEN u16 LE][PAYLOAD...]
	//
	// Framer accumulates arbitrary BLE notification chunks and
	// extracts complete frames while being robust against:
	//
	//   - split frames (header / payload arriving separately).
	//   - bogus LEN values (sanity-capped via MAX_LEN).
	//
	// It also attempts to "resync" by skipping bytes until a plausible
	// header is found.
	//
	// NOTE: All app-level binary ops (B0/B1/B2/B3, A0..A3, C0..C4, D0/D1)
	//       go through this framing layer.
	////////////////////////////////////////////////////////////////////
	private fun u16le(x: Int) = byteArrayOf((x and 0xFF).toByte(), ((x ushr 8) and 0xFF).toByte())
	private fun rdU16le(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o+1].toInt() and 0xFF) shl 8)
	private data class Frame(val op: Int, val payload: ByteArray)

	private class Framer {
		private val buf = java.io.ByteArrayOutputStream()

		fun push(bytes: ByteArray): List<Frame> {
			// Log every chunk
			logd( "RX:chunk n=${bytes.size} head=${bytes.copyOfRange(0, minOf(16, bytes.size)).toHex()}")
			buf.write(bytes)

			val out = ArrayList<Frame>()
			var ba = buf.toByteArray()
			var i = 0
			val MAX_LEN = 1024  // sanity cap to reject bogus LENs from stray ASCII

			fun canReadHeader(pos: Int): Boolean = (pos + 3) <= ba.size
			fun plausibleFrameAt(pos: Int): Boolean {
				if (!canReadHeader(pos)) return false
				val op = ba[pos].toInt() and 0xFF
				val len = rdU16le(ba, pos + 1)
				// We accept any op, but len must be sane and fully available
				if (len < 0 || len > MAX_LEN) return false
				return (pos + 3 + len) <= ba.size
			}

			// RESYNC: skip garbage until a plausible [OP|LEN] fits in buffer
			while (i < ba.size && !plausibleFrameAt(i)) {
				i++
			}

			// Parse all contiguous frames
			while (plausibleFrameAt(i)) {
				val op = ba[i].toInt() and 0xFF
				val len = rdU16le(ba, i + 1)
				val pay = ba.copyOfRange(i + 3, i + 3 + len)
				out.add(Frame(op, pay))
				logd( String.format("RX:frame op=0x%02X len=%d head=%s",
					op, pay.size, pay.copyOfRange(0, minOf(16, pay.size)).toHex()))
				i += 3 + len
				// After consuming a frame, there may be stray bytes; try to resync
				while (i < ba.size && !plausibleFrameAt(i)) i++
			}

			// Keep any trailing partial data (or junk prior to a partial header) in the buffer
			if (i > 0) {
				val rest = ba.copyOfRange(i, ba.size)
				buf.reset()
				buf.write(rest)
			}
			return out
		}
	}


	// === Binary MTLS helpers ===
	private fun beInt(i: Int) = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(i).array()
	private fun leInt(i: Int) = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(i).array()
	private fun beShort(s: Int) = java.nio.ByteBuffer.allocate(2).order(java.nio.ByteOrder.BIG_ENDIAN).putShort(s.toShort()).array()
	private fun leShort(s: Int) = java.nio.ByteBuffer.allocate(2).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(s.toShort()).array()
	private fun rdU16be(b: ByteArray, off: Int): Int {
		return ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
	}

	// Put near hmacSha256() helpers
	private fun pbkdf2Sha256_bytes(passBytes: ByteArray, salt: ByteArray, iters: Int, dkLen: Int = 32): ByteArray {
		require(iters > 0) { "iters must be > 0" }
		require(dkLen > 0) { "dkLen must be > 0" }

		// 1) Try platform implementation if it exists (newer devices).
		try {
			val skf = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
			val spec = javax.crypto.spec.PBEKeySpec(
				// bytes -> ISO-8859-1 chars so bytes round-trip 1:1
				passBytes.toString(Charsets.ISO_8859_1).toCharArray(),
				salt,
				iters,
				dkLen * 8
			)
			return skf.generateSecret(spec).encoded
		} catch (_: Throwable) {
			// Fall through to manual PBKDF2-HMAC-SHA256 for older Android/provider variants (e.g., Android 7).
		}

		// 2) Manual PBKDF2-HMAC-SHA256 implementation (RFC 8018)
		val hLen = 32 // SHA-256 output bytes
		val l = (dkLen + hLen - 1) / hLen
		val r = dkLen - (l - 1) * hLen

		val mac = javax.crypto.Mac.getInstance("HmacSHA256")
		mac.init(javax.crypto.spec.SecretKeySpec(passBytes, "HmacSHA256"))

		fun int32be(i: Int): ByteArray =
			byteArrayOf(
				((i ushr 24) and 0xFF).toByte(),
				((i ushr 16) and 0xFF).toByte(),
				((i ushr 8) and 0xFF).toByte(),
				(i and 0xFF).toByte()
			)

		val out = ByteArray(dkLen)
		var outPos = 0

		val saltPlus = ByteArray(salt.size + 4)
		System.arraycopy(salt, 0, saltPlus, 0, salt.size)

		for (blockIndex in 1..l) {
			// U1 = PRF(P, S || INT(blockIndex))
			val bi = int32be(blockIndex)
			System.arraycopy(bi, 0, saltPlus, salt.size, 4)

			var u = mac.doFinal(saltPlus)
			val t = u.copyOf()

			// U2..Uc
			for (_i in 2..iters) {
				u = mac.doFinal(u)
				for (k in 0 until hLen) {
					t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
				}
			}

			val take = if (blockIndex == l) r else hLen
			System.arraycopy(t, 0, out, outPos, take)
			outPos += take
		}

		return out
	}

	// Same derivation but with "common firmware" normalizations:
	//  - NFKC to collapse visually identical sequences
	//  - trim() to drop accidental leading/trailing whitespace/newlines
	private fun normalizePasswordForFirmware(pwChars: CharArray): ByteArray {
		val s0 = String(pwChars)
		val s1 = java.text.Normalizer.normalize(s0, java.text.Normalizer.Form.NFKC)
		val s2 = s1.trim() 
		return s2.toByteArray(Charsets.UTF_8)
	}


	private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
		val mac = javax.crypto.Mac.getInstance("HmacSHA256")
		mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
		return mac.doFinal(data)
	}
	private fun hmac16(key: ByteArray, data: ByteArray) = hmacSha256(key, data).copyOf(16)

	private fun aesCtrEnc(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
		val c = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
		c.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
		return c.doFinal(plain)
	}

	////////////////////////////////////////////////////////////////////
	// Deterministic IV derivation for AES-CTR per MTLS frame.
	//
	// IV = HMAC(sessKey, "IV"||0x00||sid||dir||seq)[0..15]
	//
	// dir = 'C' for client-to-server, 'S' for server-to-client.
	// sid = session id (32-bit).
	// seq = 16-bit sequence number.
	////////////////////////////////////////////////////////////////////
	private fun mtlsIv(kIv: ByteArray, sid: Int, dir: Char, seq: Int): ByteArray {
		val ivMsg = java.io.ByteArrayOutputStream().apply {
			write(byteArrayOf('I'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())) // "IV1"
			write(beInt(sid))
			write(byteArrayOf(dir.code.toByte()))
			write(beShort(seq))
		}.toByteArray()
		return hmacSha256(kIv, ivMsg).copyOf(16)
	}

	////////////////////////////////////////////////////////////////////
	// wrapB3
	//
	// Wrap inner app frame [OP|LEN|PAYLOAD] into an encrypted B3 frame:
	//
	//   1) Build IV from (sid, 'C', seq).
	//   2) AES-CTR encrypt inner frame with sessKey.
	//   3) MAC = HMAC(sessKey, "ENCM"||sid||'C'||seq||cipher)[0..16].
	//   4) Payload = [seq_le16][cipherLen_le16][cipher][mac16].
	//   5) Outer frame = [0xB3][LEN_le16][Payload].
	//
	// seqOut is incremented modulo 2^16 for each sent frame.
	////////////////////////////////////////////////////////////////////
	private fun wrapB3(plainAppFrame: ByteArray): ByteArray {
		val st = mtls ?: error("no mtls")
		val kEnc = st.kEnc ?: error("no kEnc")
		val kMac = st.kMac ?: error("no kMac")
		val kIv  = st.kIv  ?: error("no kIv")

		val seq = st.seqOut and 0xFFFF

		// Match dongle behavior: it drops session at 0xFFFF (avoid IV reuse)
		if (seq == 0xFFFF) {
			mtls = null
			_connected.postValue(false)
			throw IllegalStateException("MTLS seqOut wrap imminent; dropped session")
		}

		val iv  = mtlsIv(kIv, st.sid, 'C', seq)
		val enc = aesCtrEnc(kEnc, iv, plainAppFrame)

		val macData = java.io.ByteArrayOutputStream().apply {
			write("ENCM".toByteArray())
			write(beInt(st.sid))
			write(byteArrayOf('C'.code.toByte()))
			write(beShort(seq))
			write(enc)
		}.toByteArray()
		val mac = hmac16(kMac, macData)

		// B3 payload fields are BE on dongle: seq2/clen2 big-endian
		val pay = java.io.ByteArrayOutputStream().apply {
			write(beShort(seq))
			write(beShort(enc.size))
			write(enc)
			write(mac)
		}.toByteArray()

		st.seqOut = (seq + 1) and 0xFFFF
		return byteArrayOf(0xB3.toByte()) + u16le(pay.size) + pay  // outer LEN stays LE (matches dongle)
	}
	
	private fun resolveTxAddress(addressOverride: String? = null): String? {
		return addressOverride
			?: currentAddress
			?: PreferencesUtil.getOutputDeviceId(appCtx)
	}
	
	////////////////////////////////////////////////////////////////////	
	// Low-level send of a single framed message over the NUS TX
	// characteristic. Used for handshake/control ops:
	//
	//   op      : top-level operation id (e.g. 0xB1, 0xB2, 0xA0...).
	//   payload : frame payload (NOT including [OP|LEN]).
	//   addressOverride : optional explicit MAC (e.g. during handshake)
	//                     otherwise falls back to prefs device.
	////////////////////////////////////////////////////////////////////
	private fun sendRawFrame(
		op: Int,
		payload: ByteArray,
		addressOverride: String? = null,
		cb: (Boolean, String?) -> Unit
	) {
		val addr = resolveTxAddress(addressOverride)
		if (addr.isNullOrBlank()) {
			cb(false, "No device")
			return
		}

		bumpIdleTimer()

		val frame = byteArrayOf(op.toByte()) + u16le(payload.size) + payload
		ensureMgr().writeOrConnect(addr, SERVICE_UUID, CHAR_UUID, frame, onResult = cb)
	}

	////////////////////////////////////////////////////////////////////
	// Wait for the next Frame matching [predicate] using streaming.
	//
	// - Starts a fresh notification stream.
	// - Feeds all chunks into Framer.
	// - Stops as soon as a matching Frame is seen OR timeout hits.
	// - Hard timeout is independent from BLE notify traffic.
	////////////////////////////////////////////////////////////////////
	private fun awaitNextFrame(
		timeoutMs: Long,
		predicate: ((Frame) -> Boolean)? = null,
		onResult: (Frame?) -> Unit
	) {
		val framer = Framer()
		var done = false
		val handler = android.os.Handler(android.os.Looper.getMainLooper())

		fun finish(f: Frame?) {
			if (done) return
			done = true
			ensureMgr().stopNotificationStream()
			onResult(f)
		}

		// Hard timeout guard independent of incoming notifications
		val to = Runnable {
			logd( "RX: awaitNextFrame TIMEOUT (${timeoutMs}ms) with no match")
			finish(null)
		}
		handler.postDelayed(to, timeoutMs)

		logd( "RX: awaitNextFrame — stream START")
		ensureMgr().startNotificationStream { chunk ->
			if (done) return@startNotificationStream
			
			bumpIdleTimer() // prevents idle drop during long listening phases.
			
			val frames = framer.push(chunk)
			val hit = frames.firstOrNull { predicate?.invoke(it) ?: true }
			if (hit != null) 
			{
				logd( String.format("RX: awaitNextFrame — match op=0x%02X len=%d", hit.op, hit.payload.size))
				handler.removeCallbacks(to)
				finish(hit)
			}
		}
	}

	////////////////////////////////////////////////////////////////////
	// Binary APPKEY provisioning (A0/A2/A3/A1).
	//
	// Sequence:
	//
	//   A0 -> device            : "GET_APPKEY" (no payload)
	//   A2 <- device (op=0xA2)  : [salt16][iters4 LE][chal16]
	//   A3 -> device (op=0xA3)  : HMAC(PBKDF2(pw,salt,iters), "APPKEY"||chal)
	//   A1 <- device (op=0xA1)  : APPKEY (either raw 32 bytes or
	//                             wrapped 48 bytes = cipher32||mac16)
	//
	// Additional behaviour:
	//   - If no password provided, ask passwordPrompt UI provider.
	//   - First try "raw" UTF-8 password.
	//   - If proof rejected, retry with NFKC-normalized + trimmed password.
	//   - Supports wrapped APPKEYs (AES-CTR + HMAC integrity).
	//
	// On success:
	//   - APPKEY is decrypted (if needed) and stored via BleAppSec.putKey().
	////////////////////////////////////////////////////////////////////
	private fun ensureAppKeyCachedBinary(
		address: String,
		timeoutMs: Long = 6000L,
		forceFetch: Boolean = false,
		userPassword: CharArray? = null,
		onDone: (Boolean, String?) -> Unit
	) {
		if (!forceFetch) {
			BleAppSec.getKey(appCtx, address)?.let { onDone(true, null); return }
		}

		// If we don't have a password, ask the UI provider here.
		if (userPassword == null || userPassword.isEmpty()) {
			val ask = passwordPrompt
			if (ask == null) {
				loge("APPKEY: no password prompt provider set")
				onDone(false, "No password UI")
				return
			}
			mainHandler.post {
				ask(appCtx) { chars ->
					if (chars == null || chars.isEmpty()) {
						onDone(false, "Password cancelled")
					} else {
						val pwLocal = chars.copyOf()
						java.util.Arrays.fill(chars, '\u0000')

						ensureAppKeyCachedBinary(address, timeoutMs, true, pwLocal) { ok, err ->
							java.util.Arrays.fill(pwLocal, '\u0000')
							onDone(ok, err)
						}
					}
				}
			}
			return
		}

		logd("APPKEY: sending A0 (GET_APPKEY) — expecting A2 within ${timeoutMs}ms")
		ensureMgr().stopNotificationStream()

		sendRawFrame(0xA0, ByteArray(0)) { ok, err ->
			if (!ok) { onDone(false, err); return@sendRawFrame }

			awaitNextFrame(timeoutMs, predicate = { it.op == 0xA2 || it.op == 0xFF }) { f ->
				if (f == null) {
					onDone(false, "No CHALLENGE")
					return@awaitNextFrame
				}
				if (f.op == 0xFF) {
					onDone(false, mapAppKeyErrorFromDevice(f.payload))
					return@awaitNextFrame
				}

				val pay = f.payload
				if (pay.size != (16 + 4 + 16)) { onDone(false, "Bad CHALLENGE"); return@awaitNextFrame }

				val salt = pay.copyOfRange(0, 16)
				val iters = java.nio.ByteBuffer.wrap(pay.copyOfRange(16, 20))
					.order(java.nio.ByteOrder.LITTLE_ENDIAN).int
				val chal = pay.copyOfRange(20, 36)

				logd("APPKEY: challenge salt=${salt.toHex()} iters=$iters chal=${chal.toHex()}")

				val passChars = userPassword.copyOf()

				// Offload PBKDF2/HMAC to background thread (Android 7 can be slow; avoid blocking BLE callback thread)
				Thread {
					try {
						val msg = java.io.ByteArrayOutputStream().apply {
							write("APPKEY".toByteArray()); write(chal)
						}.toByteArray()

						val passRawBytes = String(passChars).toByteArray(Charsets.UTF_8)
						val passNormBytes = normalizePasswordForFirmware(passChars)

						val verif_raw = pbkdf2Sha256_bytes(passRawBytes, salt, iters)
						val mac_raw = hmacSha256(verif_raw, msg)

						val verif_norm = pbkdf2Sha256_bytes(passNormBytes, salt, iters)
						val mac_norm = hmacSha256(verif_norm, msg)

						fun sendProof(mac: ByteArray, then: (Boolean, Frame?) -> Unit) {
							sendRawFrame(0xA3, mac) { ok2, err2 ->
								if (!ok2) { onDone(false, err2); return@sendRawFrame }
								awaitNextFrame(timeoutMs, predicate = { it.op == 0xA1 || it.op == 0xFF }) { f2 ->
									then(f2 != null && f2.op == 0xA1, f2)
								}
							}
						}

						fun tryUnwrapA1Maybe(verif: ByteArray, chalLocal: ByteArray, payload: ByteArray): ByteArray? {
							if (payload.size == 32) return payload

							if (payload.size == 48) {
								val cipher = payload.copyOfRange(0, 32)
								val macIn = payload.copyOfRange(32, 48)

								val wrapMsg = java.io.ByteArrayOutputStream().apply {
									write("AKWRAP".toByteArray()); write(chalLocal)
								}.toByteArray()
								val wrapKey = hmacSha256(verif, wrapMsg)

								val macMsg = java.io.ByteArrayOutputStream().apply {
									write("AKMAC".toByteArray()); write(chalLocal); write(cipher)
								}.toByteArray()
								val macExp = hmacSha256(wrapKey, macMsg).copyOfRange(0, 16)
								if (!macExp.contentEquals(macIn)) {
									loge("APPKEY: wrapped A1 MAC mismatch")
									return null
								}

								val ivMsg = java.io.ByteArrayOutputStream().apply {
									write("AKIV".toByteArray()); write(chalLocal)
								}.toByteArray()
								val iv16 = hmacSha256(verif, ivMsg).copyOfRange(0, 16)

								val plain = aesCtrEnc(wrapKey, iv16, cipher)
								return if (plain.size == 32) plain else null
							}

							loge("APPKEY: unexpected A1 payload len=${payload.size}")
							return null
						}

						// RAW first
						sendProof(mac_raw) { okRaw, f2 ->
							if (okRaw && f2 != null && f2.op == 0xA1) {
								val maybeKey = tryUnwrapA1Maybe(verif_raw, chal, f2.payload)
								if (maybeKey != null && maybeKey.size == 32) {
									BleAppSec.putKey(appCtx, address, maybeKey)
									java.util.Arrays.fill(passChars, '\u0000')
									onDone(true, null)
									return@sendProof
								}
							}

							if (f2 != null && f2.op == 0xFF) {
								val errMsg = mapAppKeyErrorFromDevice(f2.payload)
								java.util.Arrays.fill(passChars, '\u0000')
								onDone(false, errMsg)
								return@sendProof
							}

							// Retry normalized/trimmed (new challenge)
							logd("APPKEY: RAW proof rejected — retrying with normalized/trimmed…")

							sendRawFrame(0xA0, ByteArray(0)) { okR, errR ->
								if (!okR) { onDone(false, errR); return@sendRawFrame }

								awaitNextFrame(timeoutMs, predicate = { it.op == 0xA2 || it.op == 0xFF }) { fR ->
									if (fR == null) {
										onDone(false, "No CHALLENGE (retry)")
										return@awaitNextFrame
									}
									if (fR.op == 0xFF) {
										onDone(false, mapAppKeyErrorFromDevice(fR.payload))
										return@awaitNextFrame
									}

									val payR = fR.payload
									if (payR.size != 36) { onDone(false, "Bad CHALLENGE (retry)"); return@awaitNextFrame }

									val saltR = payR.copyOfRange(0, 16)
									val itersR = java.nio.ByteBuffer.wrap(payR.copyOfRange(16, 20))
										.order(java.nio.ByteOrder.LITTLE_ENDIAN).int
									val chalR = payR.copyOfRange(20, 36)

									val msgR = java.io.ByteArrayOutputStream().apply {
										write("APPKEY".toByteArray()); write(chalR)
									}.toByteArray()

									val verifR = pbkdf2Sha256_bytes(passNormBytes, saltR, itersR)
									val macR = hmacSha256(verifR, msgR)

									sendProof(macR) { okNorm, f3 ->
										if (!okNorm || f3 == null || f3.op != 0xA1) {
											if (f3 != null && f3.op == 0xFF) {
												onDone(false, mapAppKeyErrorFromDevice(f3.payload))
											} else {
												onDone(false, "Proof rejected")
											}
											java.util.Arrays.fill(passChars, '\u0000')
											return@sendProof
										}

										val maybeKeyN = tryUnwrapA1Maybe(verifR, chalR, f3.payload)
										if (maybeKeyN == null || maybeKeyN.size != 32) {
											java.util.Arrays.fill(passChars, '\u0000')
											onDone(false, "Proof rejected")
											return@sendProof
										}

										BleAppSec.putKey(appCtx, address, maybeKeyN)
										java.util.Arrays.fill(passChars, '\u0000')
										onDone(true, null)
									}
								}
							}
						}
					} catch (t: Throwable) {
						loge("APPKEY: KDF/proof computation failed", t)
						try { java.util.Arrays.fill(passChars, '\u0000') } catch (_: Throwable) {}
						onDone(false, "KDF/proof failed: ${t.message}")
					}
				}.start()
			}
		}
	}


	///////////////////////////////////////////
	private fun genP256(): java.security.KeyPair 
	{ 
		return java.security.KeyPairGenerator.getInstance("EC").apply{
					initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
				}.generateKeyPair() 
	}
	
	// Convert X.509 EC public key to uncompressed P-256 (65 bytes: 0x04 || X || Y).
	// HKDF-like extract+expand used by dongle (SHA-256, 32-byte output).	
	private fun pubUncompressed(pub: java.security.PublicKey): ByteArray { 
		val x509 = pub.encoded
		return x509.copyOfRange(x509.size - 65, x509.size)
	}
	
	// fix crash on andro 7
	fun ecdh(priv: java.security.PrivateKey, srvPub65: ByteArray): ByteArray {
		val x = java.math.BigInteger(1, srvPub65.copyOfRange(1, 33))
		val y = java.math.BigInteger(1, srvPub65.copyOfRange(33, 65))

		// Android 7 can throw: NoSuchAlgorithmException: EC AlgorithmParameters not available
		// Fallback: derive ECParameterSpec by generating a temporary P-256 keypair and reading its params.
		val params: java.security.spec.ECParameterSpec = try {
			java.security.AlgorithmParameters.getInstance("EC").apply {
				init(java.security.spec.ECGenParameterSpec("secp256r1"))
			}.getParameterSpec(java.security.spec.ECParameterSpec::class.java)
		} catch (_: Throwable) {
			val kpg = java.security.KeyPairGenerator.getInstance("EC")
			kpg.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
			val tmpPub = kpg.generateKeyPair().public as java.security.interfaces.ECPublicKey
			tmpPub.params
		}

		val kf = java.security.KeyFactory.getInstance("EC")
		val pubSpec = java.security.spec.ECPublicKeySpec(java.security.spec.ECPoint(x, y), params)
		val srvPub = kf.generatePublic(pubSpec)

		val ka = javax.crypto.KeyAgreement.getInstance("ECDH")
		ka.init(priv)
		ka.doPhase(srvPub, true)
		return ka.generateSecret()
	}
	
	private fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray): ByteArray { 
		val prk = hmacSha256(salt, ikm)
		val mac = javax.crypto.Mac.getInstance("HmacSHA256")
		mac.init(javax.crypto.spec.SecretKeySpec(prk, "HmacSHA256"))
		mac.update(info); mac.update(byteArrayOf(0x01))
		return mac.doFinal().copyOf(32)
	}

    // Map low-level 0xFF APPKEY errors into human-readable text.
    private fun mapAppKeyErrorFromDevice(payload: ByteArray?): String {
        if (payload == null || payload.isEmpty()) return "Device error"

        val raw = payload.toString(Charsets.UTF_8)

        return when {
			raw.contains("LOCKED_SINGLE_NEED_RESET", ignoreCase = true) ->
				"Dongle is locked (single-app strict mode). To provision a new app you must factory reset the dongle."
			
            raw.startsWith("already set", ignoreCase = true) ->
                "Cannot get APPKEY: dongle is already provisioned in single-app mode. " +
                "To pair a new app you need to reset the dongle to factory defaults."

            raw.startsWith("KDF missing", ignoreCase = true) ->
                "Dongle is missing setup password parameters. Run the Wi-Fi/setup portal again or reset to factory defaults."

            raw.startsWith("GET_APPKEY blocked", ignoreCase = true) ->
                "Too many failed APPKEY attempts on this boot. Power-cycle the dongle and try again."

            raw.startsWith("bad proof", ignoreCase = true) ->
                "Wrong setup password. Please check the password and try again."

            raw.startsWith("HMAC fail", ignoreCase = true) ->
                "Internal error while verifying APPKEY. Try again or reset the dongle."

            raw.startsWith("no pending chal", ignoreCase = true) ->
                "APPKEY flow is out of sync. Please retry."

            raw.startsWith("send fail", ignoreCase = true) ->
                "Failed to send the encrypted APPKEY to the app. Check the BLE link and try again."

            else -> "Device error: $raw"
        }
    }

    // Map 0xFF during B1/B2 handshake into a more specific error.
    private fun mapHandshakeErrorFromDevice(payload: ByteArray?): String {
        if (payload == null || payload.isEmpty()) return "Handshake failed"

        val raw = payload.toString(Charsets.UTF_8)

        return when {
            // We keep the keyword BADMAC in the string so we can detect it later.
            raw.startsWith("BADMAC", ignoreCase = true) ->
                "Handshake failed (APPKEY BADMAC)"

            raw.startsWith("DERIVE", ignoreCase = true) ->
                "Handshake failed (ECDH/HKDF error)"

            else -> "Handshake device error: $raw"
        }
    }

	///////////////////////////////////////////////////
	fun connectAndEstablishSecure(
		onDone: ((Boolean, String?) -> Unit)? = null
	) {
		// Keep the old connectInProgress guard semantics
		if (connectInProgress) {
			onDone?.invoke(false, "Connecting to dongle, please wait…")
			return
		}

		// Reuse the main connect flow (handles APPKEY missing + BADMAC + prompt if available)
		connectAndFetchLayoutSimple(
			timeoutMs = 3500L,
			retries = 2,
			allowPrompt = (passwordPrompt != null),
			onProgress = null,
			onDone = onDone
		)
	}


	////////////////////////////////////////////////////////////////////
	// Send one app-level operation under MTLS.
	//
	// If sessKey is not yet available:
	//   - run connectAndEstablishSecure() first,
	//   - then re-invoke sendAppFrame() recursively.
	//
	// inner frame = [OP u8][LEN u16 LE][PAYLOAD]
	// outer frame = B3 encrypted (see wrapB3()).
	////////////////////////////////////////////////////////////////////
	private fun sendAppFrame(
		op: Int,
		payload: ByteArray,
		addressOverride: String? = null,
		stillWanted: () -> Boolean = { true },
		onResult: (Boolean, String?) -> Unit
	) {
		val addr = resolveTxAddress(addressOverride)
			?: run { onResult(false, "No device"); return }

		fun doSend(alreadyReprovisioned: Boolean) {
			// If MTLS not ready, establish it to *this addr* (never prefs-only).
			val st = mtls
			if (st?.sessKey == null) {
				// Pin target before handshake so any immediate follow-up ops stay on this device.
				setTarget(addr)

				connectAndEstablishSecureTo(
					address = addr,
					connectTimeoutMs = 1500L,
					b0TimeoutMs = 5000L,
					retries = 0,
					manageConnectInProgress = true
				) { ok, err ->
					if (ok) {
						// retry same op pinned to same addr
						doSend(alreadyReprovisioned)
						return@connectAndEstablishSecureTo
					}

					val canPrompt = (passwordPrompt != null)
					val e = err ?: "Handshake failed"

					val needsReprov =
						canPrompt && !alreadyReprovisioned &&
						(e.contains("BADMAC", ignoreCase = true) || e.contains("APPKEY missing", ignoreCase = true))

					if (!needsReprov) {
						onResult(false, err)
						return@connectAndEstablishSecureTo
					}

					// If the stored APPKEY is wrong (BADMAC), wipe it before re-provisioning.
					if (e.contains("BADMAC", ignoreCase = true)) {
						try { BleAppSec.clearKey(appCtx, addr) } catch (_: Throwable) {}
					}

					requestAndStoreAppKeyWithPrompt(
						address = addr,
						forcePrompt = true
					) { okP, errP ->
						if (!okP) {
							onResult(false, errP ?: err ?: "APPKEY missing")
							return@requestAndStoreAppKeyWithPrompt
						}

						// Force a fresh handshake with the new key
						mtls = null
						doSend(true)
					}
				}
				return
			}

			// The caller may have given up during a reconnect or a password prompt
			if (!stillWanted()) { onResult(false, "Cancelled"); return }

			val inner = byteArrayOf(op.toByte()) + u16le(payload.size) + payload
			val b3 = wrapB3(inner)

			bumpIdleTimer()

			logd("TX_TARGET: currentAddress=$currentAddress pref=${PreferencesUtil.getOutputDeviceId(appCtx)} using=$addr op=0x${op.toString(16)}")

			ensureMgr().writeOrConnect(addr, SERVICE_UUID, CHAR_UUID, b3) { okW, errW ->
				onResult(okW, errW)
			}
		}

		doSend(false)
	}

	////////////////////////////////////////////////////////////////////	
	// Await a single secure reply inside a B3 frame.
	//
	//  - Filters only B3 frames from the stream.
	//  - Verifies HMAC and decrypts cipher using sessKey.
	//  - Unpacks inner [OP|LEN|PAYLOAD] and checks expectOp.
	//  - Returns PAYLOAD bytes if everything is valid.
	//
	// Direction is 'S' (server->client) for inbound frames.
	////////////////////////////////////////////////////////////////////
	private fun awaitAppReply(timeoutMs: Long, expectOp: Int, onResult: (ByteArray?) -> Unit) 
	{
		// We’ll scan frames until we see a B3; then decrypt; then parse inner [OP|LEN|PAYLOAD]
		val framer = Framer()

		val st = mtls ?: return onResult(null)
		val kEnc = st.kEnc ?: return onResult(null)
		val kMac = st.kMac ?: return onResult(null)
		val kIv  = st.kIv  ?: return onResult(null)

		fun tryInner(frame: Frame): ByteArray? {
			if (frame.op != 0xB3) {
				// If dongle forces re-handshake mid-stream, you'll see a fresh B0.
				if (frame.op == 0xB0) {
					mtls = null
					_connected.postValue(false)
				}
				return null
			}

			val p = frame.payload
			if (p.size < 2 + 2 + 16) return null

			// seq/clen are BE now
			val seq  = rdU16be(p, 0)
			val clen = rdU16be(p, 2)
			if (p.size != 2 + 2 + clen + 16) return null

			val cipher = p.copyOfRange(4, 4 + clen)
			val macIn  = p.copyOfRange(4 + clen, 4 + clen + 16)

			// replay protection (server->client)
			if (seq != (st.seqIn and 0xFFFF)) return null

			val macData = java.io.ByteArrayOutputStream().apply {
				write("ENCM".toByteArray())
				write(beInt(st.sid))
				write(byteArrayOf('S'.code.toByte()))
				write(beShort(seq))
				write(cipher)
			}.toByteArray()
			val macExp = hmac16(kMac, macData)
			if (!macExp.contentEquals(macIn)) {
				// If the dongle dropped session, this will happen; force reconnect path
				mtls = null
				_connected.postValue(false)
				return null
			}

			val iv = mtlsIv(kIv, st.sid, 'S', seq)
			val plain = aesCtrEnc(kEnc, iv, cipher)

			if (plain.size < 3) return null
			val op = plain[0].toInt() and 0xFF
			val L  = rdU16le(plain, 1)
			if (plain.size != 3 + L) return null

			st.seqIn = (st.seqIn + 1) and 0xFFFF

			return if (op == expectOp) plain.copyOfRange(3, 3 + L) else null
		}

		// First one-shot, then stream if needed
		ensureMgr().awaitNextNotification(timeoutMs) { first ->
			if (first == null) { onResult(null); return@awaitNextNotification }
			val frames1 = framer.push(first)
			frames1.forEach { tryInner(it)?.let { pay -> onResult(pay); return@awaitNextNotification } }

			ensureMgr().startNotificationStream { chunk ->
				val framesN = framer.push(chunk)
				framesN.forEach { tryInner(it)?.let { pay ->
					ensureMgr().stopNotificationStream(); onResult(pay); return@startNotificationStream
				} }
			}
		}
	}

	////////////////////////////////////////////////////////////////////
	// Send string via secure app channel and wait for MD5 confirmation.
	//
	//   1) Optionally append '\n' depending on Settings.
	//   2) Compute MD5 of the exact bytes sent.
	//   3) Send D0 (op=0xD0) with payload = raw string bytes, one part
	//      at a time (see splitForTyping); steps 2-5 repeat per part.
	//   4) Wait for D1 (op=0xD1) payload = [status1][md5(16)].
	//   5) Success if status == 0 and MD5 matches.
	//
	// This gives the app an integrity check that the dongle received
	// the same bytes the app intended to type.
	////////////////////////////////////////////////////////////////////
	fun sendStringAwaitHash(
		value: String,
		timeoutMs: Long = 6000L,
		onResult: (Boolean, String?) -> Unit
	) {
        //if (failIfConnecting(onResult)) return
		
		val addr = PreferencesUtil.getOutputDeviceId(appCtx)
		if (addr.isNullOrBlank()) { onResult(false, "No device selected"); return }

		// add newline per setting
		val raw = if (PreferencesUtil.sendNewLineAfterPassword(appCtx)) value + "\n" else value
		val parts = splitForTyping(raw)

		if (parts.size == 1) {
			if (longSendInProgress.get()) onResult(false, "Previous text is still being sent")
			else sendStringPart(parts[0], timeoutMs, onResult = onResult)
			return
		}
		sendStringParts(parts, timeoutMs, onResult)
	}

	// One D0 -> D1 exchange. [stillWanted] is checked right before the write.
	private fun sendStringPart(
		bytes: ByteArray,
		timeoutMs: Long,
		stillWanted: () -> Boolean = { true },
		onResult: (Boolean, String?) -> Unit
	) {
		val expectedMd5 = java.security.MessageDigest.getInstance("MD5").digest(bytes)

		// Send D0
		sendAppFrame(0xD0, bytes, stillWanted = stillWanted) { okW, errW ->
			if (!okW) { onResult(false, errW); return@sendAppFrame }
			// Expect D1: status1|md5[16]
			awaitAppReply(timeoutMs, expectOp = 0xD1) { pay ->
				if (pay == null || pay.size != 1+16) { onResult(false, "No/Bad D1"); return@awaitAppReply }
				val status = pay[0].toInt() and 0xFF
				val gotMd5 = pay.copyOfRange(1, 17)
				onResult(status == 0 && gotMd5.contentEquals(expectedMd5),
						 if (status == 0) null else "Non-zero status")
			}
		}
	}

	////////////////////////////////////////////////////////////////////
	// Send a long text part by part. The dongle confirms a part after it
	// has typed it, and only then the next one goes out.
	//
	// All parts must use the same secure session. If it drops, the rest is
	// abandoned: after a reconnect the text could land in another window
	// or on another dongle.
	////////////////////////////////////////////////////////////////////
	private fun sendStringParts(parts: List<ByteArray>, timeoutMs: Long, onResult: (Boolean, String?) -> Unit) {
		// Two texts must never interleave
		if (!longSendInProgress.compareAndSet(false, true)) {
			onResult(false, "Previous text is still being sent")
			return
		}

		val main = android.os.Handler(android.os.Looper.getMainLooper())
		val finished = java.util.concurrent.atomic.AtomicBoolean(false)
		var confirmed = 0
		var session: MtlsState? = null
		lateinit var watchdog: Runnable

		fun finish(ok: Boolean, err: String?) {
			if (!finished.compareAndSet(false, true)) return
			main.removeCallbacks(watchdog)
			longSendInProgress.set(false)
			onResult(ok, if (ok) null else
				"${err ?: "Send failed"}. Confirmed $confirmed of ${parts.size} parts, the next one may be typed too")
		}

		// A dropped connection can discard pending callbacks, so do not rely on them alone
		watchdog = Runnable {
			ensureMgr().stopNotificationStream()
			finish(false, "Timeout")
		}

		fun sendNext() {
			val part = confirmed
			main.removeCallbacks(watchdog)
			main.postDelayed(watchdog, timeoutMs + SEND_WATCHDOG_EXTRA_MS)

			if (part > 0 && (session == null || mtls !== session)) {
				finish(false, "Connection lost")
				return
			}
			try {
				sendStringPart(parts[part], timeoutMs, stillWanted = { !finished.get() }) { ok, err ->
					// Read here, in the reply callback, before anything can start a new session
					if (part == 0) session = mtls
					// Leave the BLE callback before starting the next write
					main.post {
						if (finished.get() || confirmed != part) return@post
						if (!ok) { finish(false, err); return@post }
						confirmed++
						if (confirmed == parts.size) finish(true, null) else sendNext()
					}
				}
			} catch (e: IllegalStateException) {
				// wrapB3() throws when the session ended or its sequence numbers ran out
				loge("sendStringParts: part $part failed", e)
				finish(false, "Connection lost")
			}
		}

		sendNext()
	}

	////////////////////////////////////////////////////////////////////
	// Split text into parts of at most [maxBytes] UTF-8 bytes. Text that
	// fits stays whole. Otherwise a part ends after its last newline if it
	// has one, and never inside a character.
	////////////////////////////////////////////////////////////////////
	internal fun splitForTyping(text: String, maxBytes: Int = MAX_STRING_CHUNK_BYTES): List<ByteArray> {
		val all = text.toByteArray(Charsets.UTF_8)
		val out = ArrayList<ByteArray>()
		var start = 0
		while (all.size - start > maxBytes) {
			var end = start + maxBytes
			// 10xxxxxx is a UTF-8 continuation byte
			while ((all[end].toInt() and 0xC0) == 0x80) end--
			for (i in end - 1 downTo start) {
				if (all[i] == '\n'.code.toByte()) { end = i + 1; break }
			}
			out.add(all.copyOfRange(start, end))
			start = end
		}
		out.add(all.copyOfRange(start, all.size))
		return out
	}

	////////////////////////////////////////////////////////////////////
	// GET_INFO (C1) -> C2
	//
	// Sends C1 with empty payload and expects C2 with ASCII INFO.
	// Parses "LAYOUT=..." and returns the layout code string.
	////////////////////////////////////////////////////////////////////
	fun getLayout(
		timeoutMs: Long = 4000L,
		addressOverride: String? = null,
		onResult: (Boolean, String?, String?) -> Unit
	) {
		sendAppFrame(0xC1, ByteArray(0), addressOverride = addressOverride) { okW, errW ->
			if (!okW) { onResult(false, null, errW); return@sendAppFrame }
			awaitAppReply(timeoutMs, expectOp = 0xC2) { pay ->
				if (pay == null) { onResult(false, null, "No INFO"); return@awaitAppReply }
				val text = pay.toString(Charsets.UTF_8)
				val m = Regex("""\bLAYOUT=([A-Z0-9_]+)""").find(text)
				val layout = m?.groupValues?.get(1)
				if (layout == null) onResult(false, null, "Parse fail: $text")
				else onResult(true, layout, null)
			}
		}
	}

	////////////////////////////////////////////////////////////////////
	// Send C4 to trigger firmware "reset to factory defaults".
	// Expects a bare ACK frame (op=0x00, empty payload) on success.
	////////////////////////////////////////////////////////////////////
	fun resetToDefault(timeoutMs: Long = 4000L, onResult: (Boolean, String?) -> Unit) 
	{
		//if (failIfConnecting(onResult)) return
		
		sendAppFrame(0xC4, ByteArray(0)) { okW, errW ->
			if (!okW) { onResult(false, errW); return@sendAppFrame }
			awaitAppReply(timeoutMs, expectOp = 0x00) { pay ->
				onResult(pay != null && pay.isEmpty(), if (pay == null) "No ACK" else null)
			}
		}
	}

    ////////////////////////////////////////////////////////////////////
    // Enable fast raw-key mode on the dongle for the current session.
    //
    // Sends C8 (SET_RAW_FAST_MODE) via MTLS with payload:
    //   [0x01] = enable
    //
    // Expects ACK (op=0x00, empty payload) on success.
    //
    // On success, fastKeysSessionEnabled is set to true. We do NOT
    // auto-disable it; firmware clears it on BLE disconnect.
    ////////////////////////////////////////////////////////////////////
    fun enableFastKeys(timeoutMs: Long = 4000L, onResult: (Boolean, String?) -> Unit) {
		//if (failIfConnecting(onResult)) return
		
        // If we already know it's on for this session, just short-circuit
        if (fastKeysSessionEnabled) {
            onResult(true, null)
            return
        }

        // Use secure app channel - sendAppFrame will establish MTLS if needed.
        val body = byteArrayOf(0x01) // 1 = enable
        sendAppFrame(0xC8, body) { okW, errW ->
            if (!okW) {
                onResult(false, errW)
                return@sendAppFrame
            }

            // Expect bare ACK (0x00, empty payload)
            awaitAppReply(timeoutMs, expectOp = 0x00) { pay ->
                val ok = (pay != null && pay.isEmpty())
                if (ok) {
                    fastKeysSessionEnabled = true
                    onResult(true, null)
                } else {
                    onResult(false, "No ACK for fast keys")
                }
            }
        }
    }

    ////////////////////////////////////////////////////////////////////
    // sendRawKeyTap (0xE0)
    //
    // Fast-path: send a single HID usage (mods + usage) optionally
    // repeated, without MD5, without ACK.
    //
    // PRECONDITIONS:
    //   - MTLS session has been established at least once (APPKEY ok).
    //   - Firmware raw-fast-mode has been enabled via C8.
    //
    // Payload format:
    //   [mods1][usage1]            (len = 2)
    //   [mods1][usage1][repeat1]   (len = 3, repeat 1..255)
    ////////////////////////////////////////////////////////////////////
    fun sendRawKeyTap(
        mods: Int,
        usage: Int,
        repeat: Int = 1,
        onResult: (Boolean, String?) -> Unit
    ) {
		//if (failIfConnecting(onResult)) return
		
        // Make sure we have a device selected
        val addr = PreferencesUtil.getOutputDeviceId(appCtx)
        if (addr.isNullOrBlank()) {
            onResult(false, "No device selected")
            return
        }

        // We expect MTLS to have run already (so firmware will accept 0xE0)
        val st = mtls
        if (st?.sessKey == null) {
            // No MTLS yet – run handshake once, then retry this call
            connectAndEstablishSecure { ok, err ->
                if (!ok) {
                    onResult(false, err)
                } else {
                    sendRawKeyTap(mods, usage, repeat, onResult)
                }
            }
            return
        }

        if (!fastKeysSessionEnabled) {
            onResult(false, "Fast keys not enabled")
            return
        }

        val rep = repeat.coerceIn(1, 255)
        val payload = if (rep <= 1) {
            byteArrayOf(mods.toByte(), usage.toByte())
        } else {
            byteArrayOf(mods.toByte(), usage.toByte(), rep.toByte())
        }

        // 0xE0 frame is intentionally sent "raw" (non-B3) for speed.
        sendRawFrame(0xE0, payload) { okW, errW ->
            onResult(okW, errW)
        }
    }

	//////////////////////////////////////////
	// Wait for B0 (server hello) after connect+notify.
	// This is the only connect "ready" signal now.
	fun waitForB0(totalTimeoutMs: Long, onDone: (b0Payload: ByteArray?) -> Unit) {
		val framer = Framer()
		var finished = false
		val handler = android.os.Handler(android.os.Looper.getMainLooper())

		fun finish(b0: ByteArray?) {
			if (finished) return
			finished = true
			try { ensureMgr().stopNotificationStream() } catch (_: Throwable) {}
			handler.removeCallbacksAndMessages(null)
			onDone(b0)
		}

		// HARD timeout independent of notifications arriving
		val to = Runnable {
			logd("CONNECT: waitForB0 HARD TIMEOUT (${totalTimeoutMs}ms)")
			finish(null)
		}
		handler.postDelayed(to, totalTimeoutMs)

		// Avoid overlapping streams from previous waits
		try { ensureMgr().stopNotificationStream() } catch (_: Throwable) {}

		ensureMgr().startNotificationStream { chunk ->
			if (finished) return@startNotificationStream
			if (chunk == null || chunk.isEmpty()) return@startNotificationStream

			val frames = framer.push(chunk)
			for (f in frames) {
				if (f.op == 0xB0) {
					finish(f.payload)
					return@startNotificationStream
				}
			}
		}
	}

	////////////////////////////////////////////////////////////////////
	// MTLS handshake from B0.
	//
	// Input: B0 payload = [srvPub65][sid_le32]
	//
	// Steps:
	//   1) Fetch APPKEY for this address (must exist).
	//   2) Generate ephemeral P-256 key pair (cliPub65).
	//   3) Build B1 payload = cliPub65 || mac16, where:
	//        mac16 = HMAC(APPKEY, "KEYX"||sid_le||srvPub||cliPub)[0..16].
	//   4) Send B1 and wait for B2 (or error frame 0xFF).
	//   5) Compute ECDH shared secret from srvPub.
	//   6) Derive sessKey = HKDF-SHA256(APPKEY, shared, "MT1"||sid_be||srvPub||cliPub).
	//   7) Verify B2 payload == HMAC(sessKey, "SFIN"||sid_le||srvPub||cliPub)[0..16].
	//   8) If OK, initialise global mtls state with (sid, sessKey, seqOut=0).
	//
	// On success, all future app ops use B3 encrypted frames.
	////////////////////////////////////////////////////////////////////
	private fun doBinaryHandshakeFromB0(
		address: String,
		b0Payload: ByteArray,
		onDone: (Boolean, String?) -> Unit
	) {
		if (b0Payload.size != 69) { onDone(false, "Bad B0"); return }
		val srvPub65 = b0Payload.copyOfRange(0, 65)
		val sid = java.nio.ByteBuffer.wrap(b0Payload, 65, 4)
			.order(java.nio.ByteOrder.BIG_ENDIAN)
			.int
			
		val appKey = BleAppSec.getKey(appCtx, address)
		if (appKey == null) {
			logd("MTLS: no APPKEY for $address – failing handshake")
			onDone(false, "APPKEY missing")
			return
		} else {
			logd("MTLS: using APPKEY for $address, len=${appKey.size}")
		}

		// B1 = cliPub65 || mac16, mac16 = HMAC(APPKEY, "KEYX"||sid||srv_pub||cli_pub)[0..16]
		val kp = genP256()
		val cliPub65 = pubUncompressed(kp.public)

		// check if this is LE on the dongle
		val keyxMsg = java.io.ByteArrayOutputStream().apply {
			write("KEYX".toByteArray())
			write(beInt(sid))
			write(srvPub65)
			write(cliPub65)
		}.toByteArray()
		val mac16 = hmac16(appKey, keyxMsg)

		// debug
		logd( "B1 sid(le)=${beInt(sid).toHex()} srv[0..4]=${srvPub65.copyOfRange(0,5).toHex()} cli[0..4]=${cliPub65.copyOfRange(0,5).toHex()} mac16=${mac16.toHex()}")


		val b1Pay = cliPub65 + mac16
		//sendRawFrame(0xB1, b1Pay) { okW, errW ->
		//	if (!okW) { onDone(false, errW); return@sendRawFrame }
		sendRawFrame(0xB1, b1Pay, addressOverride = address) { okW, errW ->
			if (!okW) {
				onDone(false, errW)
				return@sendRawFrame
			}

			awaitNextFrame(4000L, predicate = { it.op == 0xB2 || it.op == 0xFF }) { resp ->
				//if (resp == null || resp.op == 0xFF) { onDone(false, "B2 missing"); return@awaitNextFrame }
                if (resp == null) {
                    onDone(false, "B2 timeout")
                    return@awaitNextFrame
                }
                if (resp.op == 0xFF) {
                    val reason = mapHandshakeErrorFromDevice(resp.payload)
                    onDone(false, reason)
                    return@awaitNextFrame
                }				

				// Session key: HKDF-SHA256(salt=APPKEY, IKM=ECDH(shared), info="MT1"||sid||srv_pub||cli_pub)
				val shared = ecdh(kp.private, srvPub65)
				val info = java.io.ByteArrayOutputStream().apply {
					write("MT1".toByteArray())     // match firmware
					write(beInt(sid))
					write(srvPub65)
					write(cliPub65)
				}.toByteArray()
				val sess = hkdfSha256(appKey, shared, info)

				// Derive kMac *before* verifying SFIN (dongle uses kMac, not sess)
				val kEnc = hmacSha256(sess, "ENC".toByteArray())
				val kMac = hmacSha256(sess, "MAC".toByteArray())
				val kIv  = hmacSha256(sess, "IVK".toByteArray())

				// Verify B2 mac16 == HMAC(kMac, "SFIN"||sid||srv_pub||cli_pub)[0..16]
				val sfin = java.io.ByteArrayOutputStream().apply {
					write("SFIN".toByteArray())
					write(beInt(sid))
					write(srvPub65)
					write(cliPub65)
				}.toByteArray()

				val expect = hmac16(kMac, sfin)
				if (!expect.contentEquals(resp.payload)) {
					onDone(false, "SFIN mismatch")
					return@awaitNextFrame
				}

				// Now store state
				mtls = MtlsState(
					sid = sid,
					sessKey = sess,
					kEnc = kEnc,
					kMac = kMac,
					kIv  = kIv,
					seqOut = 0,
					seqIn  = 0
				)

				// new session, raw fast mode off by default
				fastKeysSessionEnabled = false  
				
				logd( "MTLS: session established (sid=$sid)")
				
				bumpIdleTimer()
				onDone(true, null)
			}
		}
	}

	///////////////////////////////////////////////////////////////////
	private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
	private fun toast(msg: String) {
		mainHandler.post {
			android.widget.Toast
				.makeText(appCtx, msg, android.widget.Toast.LENGTH_LONG)
				.show()
		}
	}
	
	// Switch off "Use external keyboard device", drop the session, and inform the user. 
    private fun disableAutoConnect(reason: String)
    {
        // If Settings has a prompt provider, back off quietly and let manual flow proceed.
        if (passwordPrompt != null) {
            disconnect()
            return
        }

        // Mark that OFF was due to an error, not user choice
        PreferencesUtil.setOutputDeviceDisabledByError(appCtx, true)
        PreferencesUtil.setUseExternalKeyboardDevice(appCtx, false)

        disconnect() // also sets _connected=false
        toast("$reason\nGo to Settings - Output device to reconnect.")        
    }

	////////////////////////////////////////////////////////////////////
	private fun reconnectExpectingB0AndHandshake(
		onProgress: SetupProgress? = null,
		onDone: (Boolean, String?) -> Unit = { _, _ -> }
	) {
		val addr = PreferencesUtil.getOutputDeviceId(appCtx)
		if (addr.isNullOrBlank()) { onDone(false, "No device"); return }

		// Fully drop old GATT
		ensureMgr().stopNotificationStream()
		ensureMgr().disconnect()

		// Give the dongle time to flip from "provisioning" to "secure ready"
		val backoffMs = 2000L   // time to wait after disconnect

		fun failAndDrop(msg: String) {
			try { ensureMgr().stopNotificationStream() } catch (_: Throwable) {}
			try { ensureMgr().disconnect() } catch (_: Throwable) {}
			setBleUp(false)
			onDone(false, msg)
		}

		// Wait for disconnect (or timeout), THEN back off, THEN reconnect
		ensureMgr().awaitDisconnected(timeoutMs = 2500L) { _ ->   // <- was 1500L
			logd("RECONNECT: disconnected (or timed out). Backing off ${backoffMs}ms before connect…")

			mainHandler.postDelayed({
				ensureMgr().connect(addr, connectTimeoutMs = 3500L) { ok, err ->
					if (!ok) {
						failAndDrop(err ?: "Reconnect failed")
						return@connect
					}

					setBleUp(true)

					ensureNotificationsEnabled(addr) { _, _ ->
					
						onProgress?.invoke(SetupStage.WAIT_B0, StageState.START, "Waiting for B0 (reconnect)")

						waitForB0(totalTimeoutMs = 5000L) { b0 ->
							if (b0 == null) {
								logd("RECONNECT: expected B0, got nothing")
								failAndDrop("No B0 after provisioning")
								return@waitForB0
							}

							doBinaryHandshakeFromB0(addr, b0) { okH, errH ->
								if (!okH) {
									failAndDrop(errH ?: "Handshake failed after provisioning")
									return@doBinaryHandshakeFromB0
								}
								
								onProgress?.invoke(SetupStage.MTLS_HANDSHAKE, StageState.OK, "Handshake OK")

								// Handshake is good — make sure the Settings toggle stays ON
								PreferencesUtil.setUseExternalKeyboardDevice(appCtx, true)
								PreferencesUtil.setOutputDeviceDisabledByError(appCtx, false)
	
								onSecureSessionReady(addr, true, onProgress, onDone)
							}
						}
					}
				}
			}, backoffMs)
		}
	}

	////////////////////////////////////////////////////////////////////
	// Call once MTLS is established to refresh layout in prefs.
	// Does not treat layout failure as a hard error.
	////////////////////////////////////////////////////////////////////
	private fun onSecureSessionReady(
		addr: String,
		fetchLayout: Boolean,
		onProgress: SetupProgress?,
		upstream: ((Boolean, String?) -> Unit)?
	) {
		_connected.postValue(true)

		if (!fetchLayout) {
			upstream?.invoke(true, null)
			return
		}

		onProgress?.invoke(SetupStage.FETCH_LAYOUT, StageState.START, "Fetching layout")

		getLayout(timeoutMs = 4000L) { okInfo, layout, errInfo ->
			if (okInfo && layout != null) {
				logd("CONNECT: secure GET_INFO -> layout=$layout")
				PreferencesUtil.setKeyboardLayout(appCtx, layout)
				onProgress?.invoke(SetupStage.FETCH_LAYOUT, StageState.OK, "Layout received")
			} else {
				logd("CONNECT: GET_INFO failed after handshake: ${errInfo ?: "unknown"}")
				onProgress?.invoke(SetupStage.FETCH_LAYOUT, StageState.FAIL, errInfo ?: "Layout failed")
			}

			upstream?.invoke(true, null)
		}
	}

	////////////////////////////////////////////////////////////////////
	// Generic INFO query over secure channel.
	// Useful for debugging / future UI that wants the full C2 text.
	////////////////////////////////////////////////////////////////////
	fun getInfo(timeoutMs: Long = 4000L, onResult: (Boolean, String?, String?) -> Unit) {
		//if (failIfConnecting { ok, err -> onResult(ok, null, err) }) return
		
		// send app op 0xC1 (GET_INFO), expect 0xC2 with ASCII payload
		sendAppFrame(0xC1, ByteArray(0)) { okW, errW ->
			if (!okW) { onResult(false, null, errW); return@sendAppFrame }
			awaitAppReply(timeoutMs, expectOp = 0xC2) { pay ->
				val txt = pay?.toString(Charsets.UTF_8)?.trim()
				if (txt.isNullOrBlank()) onResult(false, null, "Empty INFO")
				else onResult(true, txt, null)
			}
		}
	}

	////////////////////////////////////////////////////////////////////
	// SET_LAYOUT (C0) -> ACK
	//
	// Payload is a UTF-8 string layout code (e.g. "UK_WINLIN").
	// On success, device replies with empty ACK (op=0x00).
	////////////////////////////////////////////////////////////////////
	fun setLayoutString(layout: String, timeoutMs: Long = 4000L, onResult: (Boolean, String?) -> Unit) {
        //if (failIfConnecting(onResult)) return
		
		val body = layout.toByteArray(Charsets.UTF_8)
		sendAppFrame(0xC0, body) { okW, errW ->
			if (!okW) { onResult(false, errW); return@sendAppFrame }
			awaitAppReply(timeoutMs, expectOp = 0x00) { pay ->
				onResult(pay != null && pay.isEmpty(), if (pay == null) "No ACK" else null)
			}
		}
	}

	// UI bridge: injected by Settings fragment.
	//
	// Provider signature:
	//   (Context, (CharArray?) -> Unit) -> Unit
	//
	// The provider is responsible for showing a password dialog,
	// then calling the callback with:
	//   - char[] password  => user confirmed
	//   - null             => user cancelled
	private var passwordPrompt: ((Context, (CharArray?) -> Unit) -> Unit)? = null

	fun setPasswordPrompt(provider: (Context, (CharArray?) -> Unit) -> Unit) {
		passwordPrompt = provider
	}

	////////////////////////////////////////////////////////////////////
	// High-level "ask user, then fetch APPKEY" helper.
	//
	// Behaviour:
	//   - If forcePrompt == false and APPKEY already exists,
	//     returns immediately.
	//   - Otherwise, loops:
	//       * Ask passwordPrompt provider for password.
	//       * Run ensureAppKeyCachedBinary().
	//       * On success => done.
	//       * On error (not "Password cancelled") => show toast and
	//         re-prompt, giving the user another chance.
	//
	// This is only used in flows where we are allowed to show UI
	// (e.g. Settings -> Output Device connect).
	////////////////////////////////////////////////////////////////////
	fun requestAndStoreAppKeyWithPrompt(
		address: String,
		forcePrompt: Boolean = false,
		onDone: (Boolean, String?) -> Unit
	) {
		logd("DEBUG: entered requestAndStoreAppKeyWithPrompt for $address")

		// If we’re forcing a prompt (because firmware said "unprovisioned"),
		// DO NOT early-return even if a cached key exists.
		if (!forcePrompt) {
			BleAppSec.getKey(appCtx, address)?.let { onDone(true, null); return }
		}

		val ask = passwordPrompt
		logd("DEBUG: passwordPrompt provider is " + (ask != null))

		if (ask == null) {
			loge("APPKEY: no password prompt provider set")
			onDone(false, "No password UI")
			return
		}

		fun promptAndRunOnMain() {
			// ALWAYS run dialog on main thread (important for retry too)
			mainHandler.post {
				ask(appCtx) { chars ->
					if (chars == null || chars.isEmpty()) {
						onDone(false, "Password cancelled")
						return@ask
					}

					val pwLocal = chars.copyOf()
					java.util.Arrays.fill(chars, '\u0000')

					ensureAppKeyCachedBinary(
						address = address,
						timeoutMs = 6000L,
						forceFetch = true,
						userPassword = pwLocal
					) { ok, err ->
						java.util.Arrays.fill(pwLocal, '\u0000')

						if (ok) {
							onDone(true, null)
						} else {
							// Keep retrying unless user cancelled the dialog.
							when (err) {
								"Password cancelled" -> onDone(false, err)
								else -> {
									toast("Provisioning failed: ${err ?: "unknown"}. Try again.")
									// Re-open the password dialog on the main thread (dialog callbacks can arrive off-thread)
									promptAndRunOnMain()
								}
							}
						}
					}
				}
			}
		}

		// logd("APPKEY: showing password prompt")
		promptAndRunOnMain()
	}

	fun clearPasswordPrompt() { passwordPrompt = null }

	////////////////////////////////////////////////////////////////////
	// Entry point used ONLY from Settings screen.
	//
	// Similar to connectAndFetchLayoutSimple(), but with:
	//   - short timeouts,
	//   - a single retry,
	//   - allowPrompt = true (can provoke provisioning).
	////////////////////////////////////////////////////////////////////
	fun connectFromSettings(
		onProgress: SetupProgress? = null,
		onDone: ((Boolean, String?) -> Unit)? = null
	) {
		connectAndFetchLayoutSimple(
			timeoutMs = 3500L,
			retries = 1,
			allowPrompt = true,
			onProgress = onProgress,
			onDone = onDone
		)
	}

	////////////////////////////////////////////////////////////////////
	// Ensure NUS RX notifications are enabled for this device.
	//
	// Current hack implementation:
	//   - startNotificationStream() once to force CCCD write,
	//   - stop it after ~100ms,
	//   - assume CCCD is now ON.
	//
	// NOTE: This relies on BluetoothDeviceManager enabling CCCD in its
	// GATT callback. If that behaviour changes, update this helper to
	// explicitly write the CCCD descriptor instead of "priming" it.
	////////////////////////////////////////////////////////////////////
//	private fun ensureNotificationsEnabled(addr: String, onDone: (Boolean, String?) -> Unit) {
//		// Stub fall-back: start + immediately stop a stream to force CCCD = ON.
//		ensureMgr().startNotificationStream { /* prime CCCD */ }
//		android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
//			ensureMgr().stopNotificationStream()
//			onDone(true, null)
//		}, 100) // 100 ms is enough to write CCCD
//	}

	// new approach
	private fun ensureNotificationsEnabled(addr: String, onDone: (Boolean, String?) -> Unit) {
		// BluetoothDeviceManager already discovers services and writes CCCD
		// in its GATT callback, so by the time connect() reports success
		// notifications are enabled. Do not start a dummy stream here, it
		// can race with the banner/B0 and eat the first notification.
		onDone(true, null)
	}

	// True if Settings has a target dongle selected
	fun hasSelectedDevice(): Boolean {
		val addr = PreferencesUtil.getOutputDeviceId(appCtx)
		return !addr.isNullOrBlank()
	}

	// UI helper: connect to the currently selected device from prefs.
	// Used by MainActivity LED tap logic and DevicesFragment selection.
	fun connectSelectedDevice(onDone: (Boolean, String?) -> Unit) {
		// This is a user-initiated action, so we ARE allowed to prompt if a UI provider exists.
		// (Startup auto-connect paths still pass allowPrompt=false.)
		val canPrompt = (passwordPrompt != null)

		connectAndFetchLayoutSimple(
			timeoutMs = 3500L,
			retries = 1,
			allowPrompt = canPrompt,
			onDone = onDone
		)
	}

	fun userActive() {
		// only makes sense to keep a link alive if we have one
		if (bleConnected.value == true || connected.value == true) {
			bumpIdleTimer()
		}
	}
}
