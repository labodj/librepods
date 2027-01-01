package me.kavishdevar.librepods.services

import me.kavishdevar.librepods.privileged.PlaybackBuffer
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.ext.SdkExtensions
import android.provider.Settings
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.FinderPolicy
import me.kavishdevar.librepods.audio.EldDecoder
import me.kavishdevar.librepods.audio.WavWriter
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.ble.BLEManager
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemPressBud
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.data.apple.AccessoryState
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.AssistantTarget
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState
import me.kavishdevar.librepods.core.devices.format
import me.kavishdevar.librepods.core.devices.hasSameState
import me.kavishdevar.librepods.core.utils.redactMac
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.presentation.activities.AssistantActivity
import me.kavishdevar.librepods.presentation.activities.MainActivity
import me.kavishdevar.librepods.presentation.activities.VoiceWidgetActivity
import me.kavishdevar.librepods.presentation.overlays.IslandType
import me.kavishdevar.librepods.presentation.overlays.IslandWindow
import me.kavishdevar.librepods.presentation.overlays.ProximityCardWindow
import me.kavishdevar.librepods.presentation.widgets.BatteryWidget
import me.kavishdevar.librepods.presentation.widgets.NoiseControlWidget
import me.kavishdevar.librepods.privileged.MediaRoute
import me.kavishdevar.librepods.privileged.ListeningSlice
import me.kavishdevar.librepods.privileged.PrivilegedClient
import me.kavishdevar.librepods.privileged.syncBluetoothMetadata
import me.kavishdevar.librepods.utils.MediaController
import me.kavishdevar.librepods.utils.calculateLevel
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import kotlin.collections.getOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaInstant

private const val TAG = "LibrePodsService"

// Both receivers and service lifecycle callbacks run on the main thread.
internal var bluetoothReceiverRegistered = false
    private set

@SuppressLint("MissingPermission")
class LibrePodsService: Service() {
    companion object {
        private val _listeningModes = MutableStateFlow<List<ListeningModes>>(emptyList())
        internal val listeningModes = _listeningModes.asStateFlow()
    }

    private fun updateListeningModes() {
        val modes = devices.value.values.filterIsInstance<AppleDevice>().mapNotNull { it.listeningModes() }
        if (_listeningModes.value == modes) return
        _listeningModes.value = modes
        ListeningSlice.refresh(this)
    }

    inner class LocalBinder : Binder() {
        fun getService(): LibrePodsService = this@LibrePodsService
    }

    private val binder = LocalBinder()

    private val _devices = MutableStateFlow<Map<MacAddress, Device<*, *, *>>>(emptyMap())
    val devices = _devices.asStateFlow()

    private val loading = ConcurrentHashMap<MacAddress, Job>()
    private val connecting = mutableMapOf<MacAddress, Job>()
    private val disconnecting = mutableMapOf<MacAddress, Job>()
    private val serviceCoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val separation by lazy { SeparationAlerts(this, serviceCoroutineScope) }
    private val mediaRoute by lazy { MediaRoute(this) }


    private val appleRepository by lazy {
        (application as LibrePodsApplication).appleRepository
    }

    private val appDataRepository by lazy {
        (application as LibrePodsApplication).appDataRepository
    }

    private val widgetConfigRepository by lazy {
        (application as LibrePodsApplication).widgetConfigRepository
    }

    private val heartRateRepository by lazy {
        (application as LibrePodsApplication).heartRateRepository
    }


    private val bleManager by lazy {
        val settings = appDataRepository.settings.value
        BLEManager(
            context = this,
            scope = serviceCoroutineScope,

            scanMode = settings.bleScanMode,
            reportDelay = settings.bleReportDelay,

            getDevices = { devices.value }
        )
    }

    @Suppress("unused")
    private val recordingRepository by lazy {
        (application as LibrePodsApplication).recordingRepository
    }

    private val healthConnectClient by lazy {
        (application as LibrePodsApplication).healthConnectClient
    }

    private val islandWindow: IslandWindow by lazy {
        (application as LibrePodsApplication).islandWindow
    }

    private val proximityCardWindow: ProximityCardWindow by lazy {
        (application as LibrePodsApplication).proximityCardWindow
    }

    private var callListenerManager: TelephonyManager? = null
    private var cancelCallGestures: (() -> Unit)? = null

    private fun stopCallGestures() {
        val cancel = cancelCallGestures ?: return
        cancelCallGestures = null
        cancel()
    }

    private fun AppleDevice.canHandleCallGestures() =
        settings.value.headGesturesEnabled &&
        connectionState.value == ConnectionState.CONNECTED &&
        state.value.componentState.any { it.status == ComponentStatus.IN_EAR }

    private val audio by lazy { getSystemService(AudioManager::class.java)!! }
    private val modeListener = AudioManager.OnModeChangedListener { updateCallState() }
    @Volatile private var phoneBusy = false
    @Volatile private var callGeneration = 0
    private var callActive = false
    private var recovery: Job? = null
    private var callWatch: Job? = null

    private fun inCall() = phoneBusy || audio.mode != AudioManager.MODE_NORMAL

    private fun updateCallState() {
        val active = inCall()
        if (active == callActive) return
        callActive = active
        callGeneration++
        if (active) {
            callWatch = serviceCoroutineScope.launch(Dispatchers.Main) {
                PrivilegedClient.service.collect { service ->
                    if (service != null) PrivilegedClient.request { it.watchCall(true) }
                }
            }
            pendingEarRelease.values.forEach { it.cancel() }
            pendingEarRelease.clear()
            Log.d("LabAudio", "call started, ear releases cancelled")
        } else {
            callWatch?.cancel()
            PrivilegedClient.request { it.watchCall(false) }
            recovery?.cancel()
            recovery = null
        }
    }

    // Give Android first refusal. Never force the call route or reconnect all profiles.
    private fun recoverHeadset(device: AppleDevice, previous: Int) {
        val mac = device.macAddress
        if (!inCall() || recovery != null || mac in releasedForEarDetection || recentlyReleased(mac) ||
            (previous != BluetoothProfile.STATE_CONNECTED && previous != BluetoothProfile.STATE_DISCONNECTING)) return
        fun worn() = earPresenceOf(device.state.value.componentState) != EarPresence.NONE
        if (!worn() || android.os.SystemClock.elapsedRealtime() - PrivilegedClient.manualAction < 3_000) return
        updateCallState()
        recovery = serviceCoroutineScope.launch(Dispatchers.Main) {
            delay(1_250)
            if (!inCall() || !worn() || devices.value[mac] !== device || recentlyReleased(mac) ||
                android.os.SystemClock.elapsedRealtime() - PrivilegedClient.manualAction < 3_000) return@launch
            val result = withContext(Dispatchers.IO) {
                PrivilegedClient.request { it.recoverHeadset(mac.value, previous == BluetoothProfile.STATE_CONNECTED) }
            }
            Log.d("LabAudio", "call HFP loss: ${result ?: "no service"}")
        }
    }

    private val telephonyCallback = object: TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            if (callListenerManager == null) return
            phoneBusy = state != TelephonyManager.CALL_STATE_IDLE
            updateCallState()
            if (state == TelephonyManager.CALL_STATE_RINGING) {
                if (cancelCallGestures != null) return
                attemptConnect("phone")
                _devices.value.values.firstOrNull { device ->
                    device is AppleDevice && device.canHandleCallGestures()
                }?.let { device ->
                    cancelCallGestures = (device as AppleDevice).detectHeadGestures { accept ->
                        if (cancelCallGestures == null) return@detectHeadGestures
                        stopCallGestures()
                        if (!device.canHandleCallGestures()) return@detectHeadGestures
                        try {
                            val telecomManager = getSystemService(TelecomManager::class.java)

                            @Suppress("DEPRECATION")
                            if (accept) {
                                telecomManager?.acceptRingingCall(
                                    VideoProfile.STATE_AUDIO_ONLY
                                )
                                Toast.makeText(
                                    this@LibrePodsService,
                                    getString(R.string.call_accepted),
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                Toast.makeText(
                                    this@LibrePodsService,
                                    getString(R.string.call_rejected),
                                    Toast.LENGTH_SHORT
                                ).show()
                                telecomManager?.endCall()
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Could not handle call gesture", e)
                        }
                    }
                }
            } else {
                stopCallGestures()
            }
        }
    }

    private fun attemptConnect(trigger: String) {
        if (trigger == "media" && inCall()) return
        val candidates = bleManager.getCandidateDevicesForProxConnect()
        if (candidates.isEmpty()) {
            Log.d(TAG, "No valid BLE candidates found for $trigger takeover")
            return
        }

        for ((device, accessoryState) in candidates) {
            if (recentlyReleased(device.macAddress)) continue
            val settings = device.settings.value

            val shouldConnect = when (trigger) {
                "phone" -> when (accessoryState) {
                    AccessoryState.Disconnected -> settings.connectOnPhoneWhenAccessoryDisconnected
                    AccessoryState.Idle -> settings.connectOnPhoneWhenAccessoryIdle
                    AccessoryState.Music -> settings.connectOnPhoneWhenAccessoryMusic
                    else -> false
                }
                "media" -> when (accessoryState) {
                    AccessoryState.Disconnected -> settings.connectOnMediaWhenAccessoryDisconnected
                    AccessoryState.Idle -> settings.connectOnMediaWhenAccessoryIdle
                    AccessoryState.Music -> settings.connectOnMediaWhenAccessoryMusic
                    else -> false
                } else -> false
            }

            if (shouldConnect) {
                Log.i(
                    TAG,
                    "Connecting to ${device.macAddress.toRedactedString()} (state state: $accessoryState) for $trigger"
                )
                serviceCoroutineScope.launch(Dispatchers.Main) { connectDevice(device) }
                break
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        PrivilegedClient.start(this)
        serviceCoroutineScope.launch {
            BatteryWidget.refresh.collect { updateWidgets() }
        }

        observeAppSettings()

        serviceCoroutineScope.launch {
            NoiseControlWidget.observe(this@LibrePodsService, widgetConfigRepository.widgetConfigs)
        }

        audio.addOnModeChangedListener(mainExecutor, modeListener)
        updateCallState()
        registerBluetoothReceivers()

        loadDevices()

        bleManager.start()

        MediaController.initialize(
            audioManager = getSystemService(AudioManager::class.java),
            sharedPreferences = getSharedPreferences("settings", MODE_PRIVATE),
            localMac = null, // TODO: smart routing. MAC_ADDRESS message gives host mac?,
            musicPlayed = {
                attemptConnect("media")
            }
        )

        if (
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        ) {
            callListenerManager = getSystemService(TelephonyManager::class.java)
            callListenerManager?.registerTelephonyCallback(mainExecutor, telephonyCallback)
        }

        startForegroundNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val address = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)
                    val device = devices.value.values.find { it.macAddress.value == address }
                    if (device is AppleDevice) onDeviceConnected(device.bluetoothDevice)
                }
                LibrePodsIntents.ACTION_CONNECT -> {
                    val macAddress = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)?.let { MacAddress(it) }
                    val device = devices.value[macAddress]
                    device?.let(::connectDevice)
                }
                LibrePodsIntents.ACTION_SET_ANC_MODE -> {
                    val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                    val address = if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                        widgetConfigRepository.widgetConfigs.value.find { it.appWidgetId == widgetId }?.macAddress
                    } else {
                        val target = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)
                        devices.value.keys.find { it.value == target }
                    }
                    val device = devices.value[address] as? AppleDevice
                    val mode = intent.getIntExtra(LibrePodsIntents.Extras.ANC_MODE, -1)
                    if (device != null && device.listeningModes()?.available?.contains(mode) == true) {
                        device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, mode)
                    } else {
                        Log.w(TAG, "No connected device supporting requested ANC mode: $mode")
                    }
                }
            }
        }

        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        Workouts.clear()
        callListenerManager?.unregisterTelephonyCallback(telephonyCallback)
        callListenerManager = null
        stopCallGestures()
        audio.removeOnModeChangedListener(modeListener)
        if (callActive) PrivilegedClient.request { it.watchCall(false) }
        unregisterBluetoothReceivers()
        bleManager.stop()
        serviceCoroutineScope.cancel("Service stopped")
        PrivilegedClient.stop()
        _listeningModes.value = emptyList()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun onDeviceConnected(bluetoothDevice: BluetoothDevice) {
        val mac = MacAddress(bluetoothDevice.address)
        if (connecting[mac]?.isActive == true ||
            (disconnecting[mac]?.isActive != true && devices.value[mac]?.connectionState?.value == ConnectionState.CONNECTED)
        ) {
            Log.d(TAG, "Device already connected: ${bluetoothDevice.address}")
            return
        }

        val device = devices.value[mac] ?: createDevice(bluetoothDevice)

        if (device == null) {
            Log.d(TAG, "Unsupported device connected: ${bluetoothDevice.address}")
            return
        }

        _devices.update { it + (device.macAddress to device) }
        connectDevice(device)
    }

    private fun connectDevice(device: Device<*, *, *>) {
        val mac = device.macAddress
        if (connecting[mac]?.isActive == true) return
        val closing = disconnecting[mac]
        connecting[mac] = serviceCoroutineScope.launch {
            closing?.join()
            loading[mac]?.join()
            device.connect()
        }
    }

    private fun onDeviceDisconnected(mac: MacAddress) {
        Log.i(TAG, "Device disconnected: $mac")
        val device = devices.value[mac]?: return
        headsetConnecting.remove(mac)
        mediaRoute.forget(mac)
        pendingEarRelease.remove(mac)?.cancel()
        pendingResume.remove(mac)?.cancel()
        MediaController.forgetPause(mac)
        releaseJobs.remove(mac)?.cancel()
        releasedForEarDetection.remove(mac)
        connecting.remove(mac)?.cancel()
        if (disconnecting[mac]?.isActive == true) return
        // An audio release can be followed by ACL loss.
        val state = device.connectionState.value
        if (device is AppleDevice && (state == ConnectionState.DISCONNECTED || state == ConnectionState.AVAILABLE)) return
        disconnecting[mac] = serviceCoroutineScope.launch {
            device.disconnect(disconnectBluetooth = false)
            updateDeviceNotification(device = device)
        }
    }

    private fun loadDevices() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
        val bluetoothAdapter = getSystemService(BluetoothManager::class.java).adapter
        val bondedDevices = bluetoothAdapter.bondedDevices

        bondedDevices.forEach { bluetoothDevice ->
            if (MacAddress(bluetoothDevice.address) in devices.value) return@forEach
            val device = createDevice(bluetoothDevice)
            if (device != null) {
                val notificationManager = getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(
                    "device_${device.macAddress}",
                    "Device ${device.metadata.value.name}",
                    NotificationManager.IMPORTANCE_LOW
                )
                notificationManager.createNotificationChannel(channel)

                _devices.update { it + (device.macAddress to device) }
                if (device.connectionState.value == ConnectionState.AVAILABLE) connectDevice(device)
            }
        }
    }

    private val audioReleases by lazy { getSharedPreferences("audio_releases", MODE_PRIVATE) }
    private val releasedForEarDetection = ConcurrentHashMap.newKeySet<MacAddress>()
    private val headsetConnecting = ConcurrentHashMap.newKeySet<MacAddress>()
    private val pendingEarRelease = ConcurrentHashMap<MacAddress, Job>()
    private val pendingResume = ConcurrentHashMap<MacAddress, CompletableDeferred<Unit>>()
    private val releaseJobs = ConcurrentHashMap<MacAddress, Job>()

    // A service restart looks like a fresh discovery. Bound the hold if we missed the lid closing.
    private fun recentlyReleased(mac: MacAddress): Boolean {
        val elapsed = System.currentTimeMillis() - audioReleases.getLong(mac.value, 0)
        return elapsed in 0L until 5.minutes.inWholeMilliseconds
    }

    private fun onAudioState(peer: BluetoothDevice, intent: Intent, otherProfile: Int) {
        val mac = MacAddress(peer.address)
        val device = devices.value[mac] as? AppleDevice ?: return
        val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
        if (PrivilegedClient.service.value != null) {
            Log.d("LabAudio", "profile=${if (intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) "A2DP" else "HFP"} state=$state")
        }
        if (intent.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
            if (state == BluetoothProfile.STATE_CONNECTING) headsetConnecting.add(mac)
            else headsetConnecting.remove(mac)
            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                recoverHeadset(device, intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1))
            }
        }
        if (state == BluetoothProfile.STATE_CONNECTED) {
            if (intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) pendingResume[mac]?.complete(Unit)
            releasedForEarDetection.remove(mac)
            audioReleases.edit().remove(mac.value).apply()
        }
        releaseJobs.remove(mac)?.cancel()
        if (state != BluetoothProfile.STATE_DISCONNECTED || mac in releasedForEarDetection ||
            device.connectionState.value != ConnectionState.CONNECTED) return
        if (intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1) == BluetoothProfile.STATE_CONNECTING) return

        if (intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
            mediaRoute.forget(mac)
            pendingEarRelease.remove(mac)?.cancel()
            pendingResume.remove(mac)?.cancel()
            MediaController.forgetPause(mac)
        }
        releaseJobs[mac] = serviceCoroutineScope.launch(Dispatchers.Main) {
            delay(3_000)
            val disconnected = profileDisconnected(device, otherProfile)
            releaseJobs.remove(mac)
            if (!disconnected || mac in releasedForEarDetection || devices.value[mac] !== device ||
                device.connectionState.value != ConnectionState.CONNECTED) return@launch
            Log.d("LabAudio", "both profiles lost, closing control channel only")
            audioReleases.edit().putLong(mac.value, System.currentTimeMillis()).apply()
            onDeviceDisconnected(mac)
        }
    }

    // One profile may have been off all along. Check this pair, not the adapter as a whole.
    private suspend fun profileDisconnected(device: AppleDevice, profile: Int): Boolean {
        val result = CompletableDeferred<Boolean>()
        val adapter = device.bluetoothAdapter
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                try {
                    result.complete(proxy.getConnectionState(device.bluetoothDevice) == BluetoothProfile.STATE_DISCONNECTED)
                } catch (_: SecurityException) {
                    result.complete(false)
                } finally {
                    adapter.closeProfileProxy(profile, proxy)
                }
            }

            override fun onServiceDisconnected(profile: Int) { result.complete(false) }
        }
        if (!adapter.getProfileProxy(this, listener, profile)) return false
        return withTimeoutOrNull(1_000) { result.await() } == true
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent) {
            val bluetoothDevice = intent.getParcelableExtra(
                "android.bluetooth.device.extra.DEVICE",
                BluetoothDevice::class.java
            )
            val action = intent.action
            if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_TURNING_OFF -> separation.reset()
                    BluetoothAdapter.STATE_OFF -> bleManager.stop()
                    BluetoothAdapter.STATE_ON -> {
                        loadDevices()
                        bleManager.start()
                    }
                }
                return
            }

            if (bluetoothDevice != null) {
                when (action) {
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> onAudioState(bluetoothDevice, intent, BluetoothProfile.HEADSET)
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> onAudioState(bluetoothDevice, intent, BluetoothProfile.A2DP)
                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        separation.reconnect(MacAddress(bluetoothDevice.address))
                        if (bluetoothDevice.uuids == null) {
                            bluetoothDevice.fetchUuidsWithSdp()
                        } else {
                            onDeviceConnected(bluetoothDevice)
                        }
                    }

                    BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED ->
                        separation.disconnectRequested(MacAddress(bluetoothDevice.address))

                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        val mac = MacAddress(bluetoothDevice.address)
                        val device = devices.value[mac] as? AppleDevice
                        if (device != null && mac !in releasedForEarDetection && !recentlyReleased(mac) &&
                            intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, -1) == BluetoothDevice.TRANSPORT_BREDR) {
                            separation.lost(device) { lostAt ->
                                devices.value[mac] === device && runCatching {
                                    FinderPolicy.stillAway(lostAt, bleManager.lastSeenAt(mac),
                                        bluetoothDevice.isConnectedLocally(), device.bluetoothAdapter.isEnabled)
                                }.getOrDefault(false)
                            }
                        }
                        onDeviceDisconnected(mac)
                    }

                    BluetoothDevice.ACTION_UUID -> if (bluetoothDevice.isConnectedLocally()) {
                        onDeviceConnected(bluetoothDevice)
                    }
                }
            }
        }
    }

    fun registerBluetoothReceivers() {
        val intentFilter = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction("android.bluetooth.device.action.ACL_CONNECTED")
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED)
            addAction("android.bluetooth.device.action.ACL_DISCONNECTED")
            addAction("android.bluetooth.device.action.UUID")
        }

        registerReceiver(bluetoothReceiver, intentFilter, RECEIVER_EXPORTED)
        bluetoothReceiverRegistered = true
    }

    fun unregisterBluetoothReceivers() {
        unregisterReceiver(bluetoothReceiver)
        bluetoothReceiverRegistered = false
    }

    private fun BluetoothDevice.isConnectedLocally(): Boolean = try {
        val method = BluetoothDevice::class.java.getMethod("isConnected")
        method.isAccessible = true
        method.invoke(this) as Boolean
    } catch (e: ReflectiveOperationException) {
        Log.w(TAG, "Could not check Bluetooth connection", e)
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "Could not check Bluetooth connection", e)
        false
    }

    private fun createDevice(
        bluetoothDevice: BluetoothDevice
    ): Device<*, *, *>? {

        val aacpUuid = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")

        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        val bluetoothAdapter = bluetoothManager.adapter

        val device = when {
            bluetoothDevice.uuids?.contains(aacpUuid) == true -> {
                Log.i(TAG, "Apple device detected: ${bluetoothDevice.address.redactMac()}")
                AppleDevice(
                    context = this,
                    bluetoothAdapter = bluetoothAdapter,
                    bluetoothDevice = bluetoothDevice,
                    currentState = if (bluetoothDevice.isConnectedLocally()) ConnectionState.AVAILABLE else ConnectionState.DISCONNECTED
                )
            }

            else -> null
        }

        when (device) {
            is AppleDevice -> loading[device.macAddress] = serviceCoroutineScope.launch {
                Log.i(TAG, "Loading device ${device.macAddress.toRedactedString()} from db")

                appleRepository.load(device.macAddress)?.let { entity ->
                    val cache = entity.cache

                    // load irk at the earliest so we can start parsing
                    val irk = entity.cache.magicKeys[MagicKeyType.IRK]
                    if (irk != null) {
                        bleManager.updateIrk(device.macAddress, irk)
                        Log.d(TAG, "Loaded IRK for device ${device.macAddress.toRedactedString()}")
                    }

                    val encKey = entity.cache.magicKeys[MagicKeyType.ENC_KEY]
                    if (encKey != null) {
                        bleManager.updateEncKey(device.macAddress, encKey)
                        Log.d(TAG, "Loaded ENC_KEY for device ${device.macAddress.toRedactedString()}")
                    }

                    device.loadInitialState(
                        state = AppleState().copy(
                            capabilities = cache.capabilities,
                            lastBattery = cache.lastBattery,
                            magicKeys = cache.magicKeys,
                            controlStates = cache.controlStates,
                        ),
                        settings = entity.settings,
                        metadata = entity.metadata
                    )
                }

                observeAppleState(device)
                observeAppleSettings(device)
                observeAppleMetadata(device)
                serviceCoroutineScope.launch { syncBluetoothMetadata(device) }
                observeAppleMicrophoneFrames(device)
                observeLongPress(device)
            }
        }

        if (device != null) observeConnectionState(device)

        return device
    }

    private suspend fun restorePlaybackBuffer(device: AppleDevice) {
        if (!PlaybackBuffer.supports(device.metadata.value.modelNumber)) return
        withContext(Dispatchers.IO) {
            PlaybackBuffer.request(this@LibrePodsService, device.macAddress.value, null, device.connectionNumber.value) {
                device.setControlCommand(ControlCommandIdentifier.JITTER_BUFFER, it)
            }
        }
    }

    fun observeConnectionState(device: Device<*, *, *>) {
        serviceCoroutineScope.launch {
            var previousConnectionState = ConnectionState.DISCONNECTED
            loading[device.macAddress]?.join()
            device.connectionState.collectLatest { state ->
                val previous = previousConnectionState
                previousConnectionState = state
                if (state == ConnectionState.CONNECTED && device is AppleDevice && device.settings.value.hrmAlertEnabled) {
                    device.startHr()
                }
                updateListeningModes()
                if (previous == ConnectionState.CONNECTED && state != previous) {
                    PlaybackBuffer.disconnected(device.macAddress.value)
                    Workouts.pause(device.macAddress.value, true)
                    mediaRoute.forget(device.macAddress)
                    releasedForEarDetection.remove(device.macAddress)
                    pendingEarRelease.remove(device.macAddress)?.cancel()
                    pendingResume.remove(device.macAddress)?.cancel()
                    MediaController.forgetPause(device.macAddress)
                }
                if (proximityCardWindow.isVisible) proximityCardWindow.updateConnectionState(state == ConnectionState.CONNECTED, device.macAddress)
                if (devices.value.size > 1 || state == ConnectionState.CONNECTED) updateWidgets()

                if (previous == ConnectionState.DISCONNECTED && state == ConnectionState.AVAILABLE) {
                    when (device) {
                        is AppleDevice -> {
                            val settings = device.settings.value
                            val state = device.state.value
                            if (
                                settings.alwaysConnectWhenAccessoryDisconnected &&
                                !recentlyReleased(device.macAddress) &&
                                state.state == AccessoryState.Disconnected &&
                                System.currentTimeMillis() - state.lastDisconnected > 5_000
                            ) {
                                // Let Android connect first. Only treat a closed lid as a cancellation
                                // after seeing it open, since some accessories never report a lid.
                                val closed = withTimeoutOrNull(3_000) {
                                    device.state.dropWhile { !it.caseLidOpen }.first { !it.caseLidOpen }
                                }
                                if (inCall() || closed != null || device.connectionState.value != ConnectionState.AVAILABLE ||
                                    !device.settings.value.alwaysConnectWhenAccessoryDisconnected
                                ) return@collectLatest

                                // Idle can also mean the buds connected to another host.
                                val accessory = device.state.value.state
                                if (accessory != AccessoryState.Disconnected &&
                                    !(accessory == AccessoryState.Idle && device.bluetoothDevice.isConnectedLocally())
                                ) return@collectLatest

                                Log.i(TAG, "device ${device.macAddress.toRedactedString()} is still available, trying AACP after Bluetooth wait")
                                device.connect()
                            }
                        }
                    }
                }
                if (state == ConnectionState.CONNECTED && device is AppleDevice &&
                    PlaybackBuffer.selected(this@LibrePodsService, device.macAddress.value) != 150) {
                    withContext(Dispatchers.IO) { PrivilegedClient.request { it.audioStatus(device.macAddress.value) } }
                    // Let A2DP settle. collectLatest cancels this on disconnect.
                    delay(1200)
                    restorePlaybackBuffer(device)
                }
            }
        }
    }

    private fun observeLongPress(device: AppleDevice) = serviceCoroutineScope.launch {
        combine(device.connectionState, device.settings, appDataRepository.state) { state, settings, app ->
            state == ConnectionState.CONNECTED && app.isPremium &&
                (settings.leftLongPressAction == StemAction.DIGITAL_ASSISTANT ||
                    settings.rightLongPressAction == StemAction.DIGITAL_ASSISTANT)
        }.distinctUntilChanged().collectLatest { enabled ->
            if (!enabled) return@collectLatest
            val command = ControlCommandIdentifier.RAW_GESTURES_CONFIG
            val controls = device.state.first {
                ControlCommandIdentifier.LISTENING_MODE in it.controlStates
            }.controlStates
            // The cached mask can outlive the Bluetooth session. Re-arm long press on every connection.
            val otherGestures = (controls[command]?.firstOrNull()?.toInt() ?: 0) and 0x08.inv()
            if (!device.setControlCommand(command, otherGestures or 0x08)) return@collectLatest
            try {
                device.events.collect { event ->
                    if (event !is AppleEvent.StemPress || event.pressType != StemPressType.LONG_PRESS) return@collect
                    val settings = device.settings.value
                    val action = if (event.bud == StemPressBud.LEFT) settings.leftLongPressAction else settings.rightLongPressAction
                    if (action == StemAction.DIGITAL_ASSISTANT) {
                        if (!inCall() &&
                            getSharedPreferences("camera_stem", MODE_PRIVATE).getBoolean(device.macAddress.value, false) &&
                            kotlinx.coroutines.withContext(Dispatchers.IO) {
                                // A failed check is not a request to launch the assistant.
                                PrivilegedClient.service.value != null &&
                                    PrivilegedClient.request { it.cameraShutter() } != false
                            }) return@collect
                        val target = if (event.bud == StemPressBud.LEFT) settings.leftAssistant else settings.rightAssistant
                        val activity = if (target == AssistantTarget.GEMINI_LIVE) VoiceWidgetActivity::class.java else AssistantActivity::class.java
                        val intent = Intent(this@LibrePodsService, activity)
                        try {
                            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (e: SecurityException) {
                            Log.w(TAG, "Assistant launch denied", e)
                        }
                    } else {
                        // Raw long press is shared by both buds. Keep the other bud's listening modes.
                        val modes = device.listeningModes() ?: return@collect
                        val selected = device.state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]
                            ?.firstOrNull()?.toInt()
                        val available = modes.available.filter { selected == null || selected and (1 shl (it - 1)) != 0 }
                        if (available.size < 2) return@collect
                        val next = available[(available.indexOf(modes.current) + 1) % available.size]
                        device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, next)
                    }
                }
            } finally {
                if (device.connectionState.value == ConnectionState.CONNECTED) {
                    val mask = device.state.value.controlStates[command]?.firstOrNull()?.toInt() ?: otherGestures
                    device.setControlCommand(command, mask and 0x08.inv())
                }
            }
        }
    }

    fun observeAppSettings(): Job {
        return serviceCoroutineScope.launch {
            appDataRepository.settings.collect { settings ->
                bleManager.updateScanSettings(settings.bleScanMode, settings.bleReportDelay)
                islandWindow.updateSettings(settings)
            }
        }
    }

    fun observeAppleState(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousState = device.state.value
            var cardShown = false

            device.state.collect { state ->
                val deviceSettings = device.settings.value

                if (state.controlStates != previousState.controlStates || state.battery != previousState.battery) updateListeningModes()

                if (state.aacpPackets.isNotEmpty() && previousState.aacpPackets.isEmpty()) {
                    if (!appDataRepository.state.value.hasConnectedToAACP) {
                        appDataRepository.updateState { it.copy(hasConnectedToAACP = true) }
                    }
                    if (appDataRepository.state.value.firstSuccessfulConnectionTime == null) {
                        appDataRepository.updateState { it.copy(firstSuccessfulConnectionTime = System.currentTimeMillis()) }
                    }
                }

                if (deviceSettings.cacheDisconnectedComponentBattery && state.battery.isNotEmpty() &&
                    !state.battery.hasSameState(previousState.battery)
                ) {
                    appleRepository.saveBattery(device.macAddress, state.battery)
                }

                if (previousState.caseLidOpen && !state.caseLidOpen) {
                    // BLE also reports a closed lid when the last charging bud is removed.
                    if (state.componentState.count { it.status == ComponentStatus.IN_CASE } == 2) {
                        MediaController.forgetPause(device.macAddress)
                    }
                    audioReleases.edit().remove(device.macAddress.value).apply()
                }

                if (state.state != previousState.state) {
                    if (state.state == AccessoryState.Disconnected) {
                        if (deviceSettings.alwaysConnectWhenAccessoryDisconnected && System.currentTimeMillis() - state.lastDisconnected > 5_000) {
                            Log.d(TAG, "device ${device.macAddress.toRedactedString()} is now disconnected, connecting")
                        }
                    }

                    if (MediaController.getMusicActive()) {
                        attemptConnect("media")
                    }
                }

                // Charging can flicker between bud reports while the lid stays open.
                if (!state.reportedLidOpen) cardShown = false
                if (state.caseLidOpen != previousState.caseLidOpen) {
                    fun inCase(bud: DeviceComponent, battery: BatteryComponent) =
                        state.componentState.any { it.component == bud && it.status == ComponentStatus.IN_CASE } ||
                            state.battery.any { it.component == battery &&
                                (it.status == BatteryStatus.CHARGING || it.status == BatteryStatus.OPTIMIZED_CHARGING) }
                    val requireBoth = appDataRepository.settings.value.proximityCardSettings.requireBothBudsInCase
                    if (!cardShown && state.caseLidOpen && deviceSettings.showBottomSheetPopup &&
                        (!requireBoth || (inCase(DeviceComponent.LEFT, BatteryComponent.LEFT) &&
                            inCase(DeviceComponent.RIGHT, BatteryComponent.RIGHT)))) {
                        cardShown = true
                        Log.d("CaseCheck", "popup show")
                        proximityCardWindow.show(
                            name = device.metadata.value.name,
                            batteries = state.battery,
                            spec = AirPodsSpecs.getSpec(device.metadata.value.model),
                            onConnect = { connectDevice(device) },
                            airPodsConnected = device.connectionState.value == ConnectionState.CONNECTED,
                            source = device.macAddress
                        )
                    } else proximityCardWindow.close(device.macAddress)
                }

                if (state.capabilities != previousState.capabilities) {
                    Log.i(
                        TAG,
                        "capabilities changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "capabilities: ${state.capabilities}")
                }

                val batteryChanged = !state.battery.hasSameState(previousState.battery)
                if (batteryChanged) {
                    Log.i(
                        TAG,
                        "battery state changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "battery state: ${state.battery.format()}. prev: ${previousState.battery.format()}")

                    Log.d(TAG, "updating widgets")
                    updateWidgets()

                    if (islandWindow.isVisible) {
                        Log.d(TAG, "updating island window")
                        islandWindow.updateBattery(state.islandBattery())
                    }

                    if (proximityCardWindow.isVisible) proximityCardWindow.updateBatteries(state.battery, device.macAddress)

                }

                if (state.componentState != previousState.componentState) {
                    Log.i(
                        TAG,
                        "component state changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "component state: ${state.componentState}")

                    val earDetectionCtrlCmdValue =
                        state.controlStates[ControlCommandIdentifier.EAR_DETECTION_CONFIG]
                            ?: byteArrayOf(0x01.toByte())
                    Log.d(
                        TAG,
                        "ear detection control command value: ${earDetectionCtrlCmdValue.toHexString()}"
                    )
                    val earDetectionEnabled = earDetectionCtrlCmdValue.firstOrNull() == 0x01.toByte() || deviceSettings.earDetectionEnabled // temporary, cache broken (?)
                    Log.d(TAG, "ear detection enabled: $earDetectionEnabled")
                    if (earDetectionEnabled) {
                        processComponentStateChange(
                            device = device,
                            previousComponentState = previousState.componentState,
                            newComponentState = state.componentState,
                            disconnectWhenNotWearing = deviceSettings.disconnectWhenNotWearing
                        )
                    }
                }

                if (state.controlStates != previousState.controlStates) {
                    Log.i(
                        TAG,
                        "control states changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(TAG, "control states: ${state.controlStates}")
                }

                if (batteryChanged || state.componentState != previousState.componentState ||
                    state.controlStates != previousState.controlStates
                ) {
                    updateDeviceNotification(device = device)
                }

                if ((state.capabilities != previousState.capabilities && state.capabilities.isNotEmpty()) ||
                    (state.controlStates != previousState.controlStates && state.controlStates.isNotEmpty())
                ) {
                    appleRepository.saveCacheFromState(device.macAddress, state)
                }

                if (state.conversationAwarenessState != previousState.conversationAwarenessState) {
                    Log.i(
                        TAG,
                        "conversation awareness state changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(
                        TAG,
                        "conversation awareness state: ${state.conversationAwarenessState}"
                    )

                    when (state.conversationAwarenessState) {
                        // Both reports ask for the same level. Don't restart a fade or undo a manual edit.
                        1, 2 -> if (state.conversationAwarenessState != 2 || previousState.conversationAwarenessState != 1) {
                            MediaController.duckVolume(
                                deviceSettings.conversationAwarenessReducedVolume.toInt(),
                                deviceSettings.conversationAwarenessFadeMs
                            )
                        }

                        3 -> MediaController.duckVolume(
                            maxOf(
                                deviceSettings.conversationAwarenessVolume,
                                deviceSettings.conversationAwarenessReducedVolume
                            ).toInt()
                        )

                        6, 7, 8, 9 -> MediaController.stopSpeaking()
                    }
                }

                if (state.hrmState != previousState.hrmState && state.hrmState == me.kavishdevar.librepods.core.data.apple.BuddyState.INACTIVE) {
                    Workouts.pause(device.macAddress.value, true)
                }
                if (state.currentHeartRate?.timestamp != previousState.currentHeartRate?.timestamp) {
                    state.currentHeartRate?.let { heartRateSample ->
                        Workouts.sample(device.macAddress.value, heartRateSample.timestamp.toEpochMilliseconds(), heartRateSample.bpm)
                        processHeartRateSample(
                            heartRateSample = heartRateSample,
                            interval = state.heartRateInterval,
                            alertThreshold = deviceSettings.hrmAlertThreshold
                        )
                    }
                }
                previousState = state
            }
        }
    }

    fun observeAppleSettings(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousSettings = device.settings.value

            device.settings.collect { settings ->
                if (settings != previousSettings) {
                    Log.i(TAG, "settings changed for device ${device.macAddress.toRedactedString()}")

                    appleRepository.saveSettings(device.macAddress, settings)
                    if (!settings.cacheDisconnectedComponentBattery && previousSettings.cacheDisconnectedComponentBattery) {
                        appleRepository.saveBattery(device.macAddress, emptySet())
                    }
                }
                previousSettings = settings
            }
        }
    }

    fun observeAppleMetadata(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousMetadata = device.metadata.value

            device.metadata.collect { metadata ->
                updateListeningModes()
                if (metadata != previousMetadata) {
                    Log.i(TAG, "metadata changed for device ${device.macAddress.toRedactedString()}")
                    Log.d(TAG, "metadata: $metadata")

                    appleRepository.saveMetadata(device.macAddress, metadata)

                    val notificationManager = getSystemService(NotificationManager::class.java)
                    val channel =
                        notificationManager.getNotificationChannel("device_${device.macAddress}")
                    if (channel != null) {
                        channel.name = "Device ${metadata.name}"
                        notificationManager.createNotificationChannel(channel)
                    }
                }
                previousMetadata = metadata
            }
        }
    }

    // Keeping A2DP streaming avoids gaps in the AirPods' microphone timestamps.
    private fun keepA2dpActive(device: AppleDevice): AudioTrack? {
        var track: AudioTrack? = null
        try {
            val audio = getSystemService(AudioManager::class.java) ?: return null
            val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            if (audio.mode != AudioManager.MODE_NORMAL || audio.isMusicActive) return null
            val output = audio.getAudioDevicesForAttributes(media).singleOrNull() ?: return null
            if (output.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                !output.address.equals(device.macAddress.value, ignoreCase = true)) return null

            val silence = ShortArray(4800)
            track = AudioTrack.Builder()
                .setAudioAttributes(media)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(silence.size * 2)
                .build()
            check(track.write(silence, 0, silence.size) == silence.size)
            check(track.setLoopPoints(0, silence.size, -1) == AudioTrack.SUCCESS)
            track.play()
            return track
        } catch (e: RuntimeException) {
            track?.release()
            Log.w(TAG, "Could not keep A2DP active during recording", e)
            return null
        }
    }

    fun observeAppleMicrophoneFrames(device: AppleDevice) {
        serviceCoroutineScope.launch {
            device.recordingSessions.collect { session ->
                val recording = session.recording
                var samples = 0L
                var packets = 0L
                val keepAlive = keepA2dpActive(device)
                try {
                    WavWriter(recording.file, sampleRate = EldDecoder.SAMPLE_RATE).use { writer ->
                        EldDecoder { pcm ->
                            writer.write(pcm)
                            samples += pcm.size / 2
                            packets++
                            // Keep waveform updates off the per-frame hot path.
                            if (packets == 1L || packets % 4 == 0L) {
                                val level = calculateLevel(pcm)
                                device.updateMicrophoneState(recording) {
                                    it.copy(
                                        isActive = true,
                                        packetsReceived = packets,
                                        durationMs = samples * 1000 / EldDecoder.SAMPLE_RATE,
                                        level = level
                                    )
                                }
                            }
                        }.use { decoder ->
                            session.frames.collect { decoder.decode(it.accessUnit) }
                            decoder.finish()
                        }
                    }
                    Log.d(TAG, "Recording finished: $packets PCM buffers, $samples samples")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Microphone recording failed", e)
                } finally {
                    keepAlive?.release()
                    device.stopRecording(recording)
                }
            }
        }
    }

    fun showIsland(
        device: Device<*, *, *>,
        type: IslandType = IslandType.CONNECTED,
        reversed: Boolean = false,
        otherDeviceName: String? = null
    ) {
        Log.d(TAG, "Showing island window")

        val state = device.state.value
        val settings = device.settings.value

        when (state) {
            is AppleState -> {
                val device = device as AppleDevice
                val state = device.state.value
                val settings = settings as AppleSettings
                val metadata = device.metadata.value

                if (state.componentState.isEmpty()) {
                    Log.w(TAG, "No component state available, can't show island")
                    return
                }

                if (settings.showIslandPopup) {
                    if (!Settings.canDrawOverlays(this)) {
                        Log.w(TAG, "No permission for SYSTEM_ALERT_WINDOW")
                        return
                    }

                    Log.i(TAG, "Showing island for device ${device.macAddress.toRedactedString()}")

                    islandWindow.show(
                        name = metadata.name,
                        batteryLevel = state.islandBattery(),
                        type = type,
                        reversed = reversed,
                        otherDeviceName = otherDeviceName,

                        openApp = {
                            val intent = Intent(
                                this,
                                MainActivity::class.java,
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                        },

                        showAdaptive = BaseCapability.ADAPTIVE_AUDIO in AirPodsSpecs.getSpec(metadata.model).baseCapabilities,
                        showOffListeningMode = state.showsOff(metadata.model),
                        noiseControlModeValue = state.controlStates[ControlCommandIdentifier.LISTENING_MODE]?.getOrNull(0)?.toInt() ?: 3,
                        onNoiseControlModeChanged = {
                            device.setControlCommand(
                                ControlCommandIdentifier.LISTENING_MODE, it
                            )
                        },
                        adaptiveStrength = state.controlStates[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.getOrNull(0)?.toInt() ?: 50,
                        onAdaptiveStrengthChanged = {
                            device.setControlCommand(
                                ControlCommandIdentifier.AUTO_ANC_STRENGTH, it
                            )
                        }
                    )
                }
            }

            else -> {
                Log.d(
                    TAG,
                    "Unsupported device state: ${device.state.value.javaClass.simpleName}, not showing island"
                )
                return
            }
        }
    }

    fun updateDeviceNotification(
        device: Device<*, *, *>
    ) {
        val notificationManager = getSystemService(NotificationManager::class.java)

        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notificationId = device.macAddress.toNotificationId()

        if (device.connectionState.value == ConnectionState.CONNECTED || device.connectionState.value == ConnectionState.AVAILABLE) {
            when (device) {
                is AppleDevice -> {
                    Log.d(
                        TAG,
                        "Updating notification for Apple device ${device.macAddress.toRedactedString()}"
                    )

                    val updatedNotificationBuilder =
                        NotificationCompat.Builder(this, "device_${device.macAddress}")
                            .setSmallIcon(R.drawable.ic_airpods)
                            .setContentTitle(device.metadata.value.name)
                            .setContentText(device.state.value.battery.joinToString(" ") { "${it.component.name[0]}: ${it.level}%" })
                            .setContentIntent(pendingIntent)
                            .setCategory(Notification.CATEGORY_STATUS)
                            .setPriority(NotificationCompat.PRIORITY_LOW)
                            .setOngoing(true)
                    if (device.connectionState.value == ConnectionState.CONNECTED) {
                        for (mode in device.listeningModes()?.available.orEmpty()) {
                            val (label, icon) = listeningModeResources(mode)
                            val intent = Intent(this, LibrePodsService::class.java).apply {
                                action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.value)
                                putExtra(LibrePodsIntents.Extras.ANC_MODE, mode)
                            }
                            updatedNotificationBuilder.addAction(
                                icon,
                                getString(label),
                                PendingIntent.getService(
                                    this, notificationId + mode, intent,
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                            )
                        }
                    } else {
                        updatedNotificationBuilder.addAction(
                            R.drawable.ic_power,
                            getString(R.string.connect),
                            PendingIntent.getService(
                                this,
                                notificationId + 5,
                                Intent(this, LibrePodsService::class.java).apply {
                                    action = LibrePodsIntents.ACTION_CONNECT
                                    putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                },
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                        )
                    }

                    val updatedNotification = updatedNotificationBuilder.build()

                    notificationManager.notify(notificationId, updatedNotification)
                }
            }

        } else {
            notificationManager.cancel(notificationId)
        }
    }

    fun startForegroundNotification() {
        val disconnectedNotificationChannel = NotificationChannel(
            "foreground_service_status",
            getString(R.string.foreground_service_status),
            NotificationManager.IMPORTANCE_NONE
        )

        val hrmAlertChannel = NotificationChannel(
            "hrm_alert",
            getString(R.string.heart_rate_alert),
            NotificationManager.IMPORTANCE_HIGH
        )

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(disconnectedNotificationChannel)
        notificationManager.createNotificationChannel(hrmAlertChannel)

        val notificationSettingsIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, "foreground_service_status")
        }

        val pendingIntentNotifDisable = PendingIntent.getActivity(
            this,
            0,
            notificationSettingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, "foreground_service_status")
            .setSmallIcon(R.drawable.ic_airpods).setContentTitle(getString(R.string.service_running))
            .setContentText(getString(R.string.foreground_notification_description))
            .setContentIntent(pendingIntentNotifDisable).setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW).setOngoing(true).build()

        try {
            startForeground(1, notification)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun updateWidgets() {
        // TODO: Room
        val widgetMobileBatteryEnabled = getSharedPreferences(
            "settings",
            MODE_PRIVATE
        ).getBoolean("show_phone_battery_in_widget", false)

        val appWidgetManager = AppWidgetManager.getInstance(this)
        val componentName = ComponentName(this, BatteryWidget::class.java)
        val widgetIds = appWidgetManager.getAppWidgetIds(componentName)
        if (widgetIds.isEmpty()) return

        val remoteViews = RemoteViews(packageName, R.layout.battery_widget).also { it ->
            val openActivityIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            it.setOnClickPendingIntent(R.id.battery_widget, openActivityIntent)

            // TODO: device-specific widgets
            val device = devices.value.values.filterIsInstance<AppleDevice>()
                .filter { it.state.value.battery.any { battery -> battery.level in 0..100 } }
                .maxByOrNull { it.connectionState.value == ConnectionState.CONNECTED }

            Log.d(TAG, "picked device: ${device?.macAddress?.toRedactedString()} for widget update")

            val leftBattery =
                device?.state?.value?.battery?.find { it.level in 0..100 && it.component == BatteryComponent.LEFT }
            val rightBattery =
                device?.state?.value?.battery?.find { it.level in 0..100 && it.component == BatteryComponent.RIGHT }
            val caseBattery =
                device?.state?.value?.battery?.find { it.level in 0..100 && it.component == BatteryComponent.CASE }

            it.setTextViewText(R.id.left_battery_widget, leftBattery?.let {
                "${it.level}%"
            } ?: "—")
            it.setProgressBar(
                R.id.left_battery_progress, 100, leftBattery?.level ?: 0, false
            )
            it.setViewVisibility(
                R.id.left_charging_icon,
                if (leftBattery?.status == BatteryStatus.CHARGING || leftBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
            )

            it.setTextViewText(R.id.right_battery_widget, rightBattery?.let {
                "${it.level}%"
            } ?: "—")
            it.setProgressBar(
                R.id.right_battery_progress, 100, rightBattery?.level ?: 0, false
            )
            it.setViewVisibility(
                R.id.right_charging_icon,
                if (rightBattery?.status == BatteryStatus.CHARGING || rightBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
            )

            it.setTextViewText(R.id.case_battery_widget, caseBattery?.let {
                "${it.level}%"
            } ?: "—")
            it.setProgressBar(
                R.id.case_battery_progress, 100, caseBattery?.level ?: 0, false
            )
            it.setViewVisibility(
                R.id.case_charging_icon,
                if (caseBattery?.status == BatteryStatus.CHARGING || caseBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
            )

            it.setViewVisibility(
                R.id.phone_battery_widget_container,
                if (widgetMobileBatteryEnabled) View.VISIBLE else View.GONE
            )
            if (widgetMobileBatteryEnabled) {
                val batteryManager = getSystemService(BatteryManager::class.java)
                val batteryLevel =
                    batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val charging =
                    batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
                it.setTextViewText(
                    R.id.phone_battery_widget, "$batteryLevel%"
                )
                it.setViewVisibility(
                    R.id.phone_charging_icon, if (charging) View.VISIBLE else View.GONE
                )
                it.setProgressBar(
                    R.id.phone_battery_progress, 100, batteryLevel, false
                )
            }
        }
        appWidgetManager.updateAppWidget(widgetIds, BatteryWidget.layouts(remoteViews, widgetMobileBatteryEnabled))
    }

    private fun processComponentStateChange(
        device: Device<*, *, *>,
        previousComponentState: Set<DeviceComponentState>,
        newComponentState: Set<DeviceComponentState>,
        disconnectWhenNotWearing: Boolean
    ) {
        val old = earPresenceOf(previousComponentState)
        val new = earPresenceOf(newComponentState)
        val mac = device.macAddress
        if (recentlyReleased(mac) || releaseJobs[mac]?.isActive == true) return
        // BLE also reports ear changes while another host owns the audio.
        if (device.connectionState.value != ConnectionState.CONNECTED) return
        val session = mac to device.connectionNumber.value

        fun releaseAfter(delayMs: Long, allowQuickReturn: Boolean = false) {
            if (inCall()) {
                Log.d("LabAudio", "ear release skipped during call")
                return
            }
            val generation = callGeneration
            fun allowed() = generation == callGeneration && !inCall() &&
                device.connectionState.value == ConnectionState.CONNECTED && session.second == device.connectionNumber.value
            pendingEarRelease.remove(mac)?.cancel()
            pendingEarRelease[mac] = serviceCoroutineScope.launch {
                delay(delayMs)
                // A short stop with the lid open need not restart Bluetooth volume negotiation.
                if (allowQuickReturn && PrivilegedClient.service.value == null &&
                    device is AppleDevice && MediaController.pausedFor(session) &&
                    device.state.value.caseLidOpen) {
                    withTimeoutOrNull(8_000L - delayMs) {
                        device.state.first { state ->
                            !state.caseLidOpen && state.componentState.count { it.status == ComponentStatus.IN_CASE } == 2
                        }
                    }
                }
                if (!pendingEarRelease.remove(mac, coroutineContext.job) || recentlyReleased(mac) ||
                    device.connectionState.value != ConnectionState.CONNECTED ||
                    session.second != device.connectionNumber.value) return@launch
                pendingResume.remove(mac)?.cancel()
                if (!allowed() || mediaRoute.release(device)) return@launch
                Log.d("LabAudio", "auto disconnect: no ear detected, service unavailable, delayMs=$delayMs")
                releasedForEarDetection.add(mac)
                device.disableAudio(::allowed)
                device.disconnectAudio(::allowed)
            }
        }

        if (old == new) {
            if (new != EarPresence.NONE || !disconnectWhenNotWearing || device !is AppleDevice) return
            if (mac in pendingResume.keys) {
                if (newComponentState.count { it.status == ComponentStatus.IN_CASE } == 2) releaseAfter(750)
                return
            }
            // Only warm up profiles we released ourselves. Playback still requires an in-ear event.
            if (mac !in releasedForEarDetection || previousComponentState.count { it.status == ComponentStatus.IN_CASE } != 2 ||
                newComponentState.none { it.status == ComponentStatus.OUT_OF_EAR } ||
                !MediaController.pausedFor(session) || MediaController.getMusicActive()) return

            val ready = CompletableDeferred<Unit>()
            pendingResume[mac] = ready
            if (!device.restoreAudioProfiles()) {
                pendingResume.remove(mac, ready)
                return
            }
            releasedForEarDetection.remove(mac)
            if (MediaController.isMediaRoutedTo(mac)) ready.complete(Unit)
            releaseAfter(10_000)
            return
        }

        pendingEarRelease.remove(mac)?.cancel()
        Log.d(TAG, "earPresence: $old -> $new")

        // new != NONE because old!=new
        if (old == EarPresence.NONE) {
            showIsland(
                device = device,
                type = IslandType.CONNECTED
            )
            Log.i(TAG, "User put in at least one component, showing island.")
        }

        if (new == EarPresence.NONE && appDataRepository.settings.value.islandSettings.keepCompactVisible) {
            islandWindow.close()
        }

        fun resumeWhenReady(ready: CompletableDeferred<Unit>, waitForHeadset: Boolean) {
            serviceCoroutineScope.launch {
                try {
                    if (withTimeoutOrNull(10_000) { ready.await() } == null) {
                        if (pendingResume.remove(mac, ready)) MediaController.forgetPause(mac)
                        return@launch
                    }
                    if (device is AppleDevice && PlaybackBuffer.selected(this@LibrePodsService, mac.value) != 150 &&
                        pendingResume[mac] === ready && session.second == device.connectionNumber.value) {
                        restorePlaybackBuffer(device)
                    }
                    if (!MediaController.pausedFor(session)) return@launch
                    if (waitForHeadset) {
                        withTimeoutOrNull(1_000) {
                            while (mac in headsetConnecting && pendingResume[mac] === ready) delay(50)
                        }
                    }
                    // A connected profile does not mean media has left the speaker yet.
                    val routed = withTimeoutOrNull(3_000) {
                        while (pendingResume[mac] === ready && !MediaController.isMediaRoutedTo(mac)) delay(50)
                    }
                    if (routed == null) {
                        if (pendingResume.remove(mac, ready)) MediaController.forgetPause(mac)
                        return@launch
                    }
                    synchronized(MediaController) {
                        if (pendingResume[mac] !== ready || recentlyReleased(mac) ||
                            device.connectionState.value != ConnectionState.CONNECTED ||
                            session.second != device.connectionNumber.value) return@launch
                        MediaController.sendPlay(source = session)
                    }
                } finally {
                    pendingResume.remove(mac, ready)
                }
            }
        }

        when {
            old == EarPresence.NONE -> {
                Log.d(
                    TAG,
                    "User put in at least one component, enabling audio for device ${device.macAddress.toRedactedString()}"
                )
                val early = pendingResume[mac]
                val routed = mediaRoute.restore(device)
                if (routed == false) {
                    MediaController.forgetPause(mac)
                    return
                }
                val restoringAudio = releasedForEarDetection.remove(mac) || early != null || routed == true
                val ready = early ?: CompletableDeferred<Unit>()
                if (routed != true) device.enableAudio()
                if (early == null) {
                    pendingResume[mac] = ready
                    if (routed == true) {
                        ready.complete(Unit)
                    } else if (restoringAudio && device is AppleDevice && device.restoreAudioProfiles()) {
                        if (MediaController.isMediaRoutedTo(mac)) ready.complete(Unit)
                    } else {
                        device.connectA2dp { ready.complete(Unit) }
                    }
                }
                resumeWhenReady(ready, restoringAudio || PrivilegedClient.service.value != null)

                if (MediaController.getMusicActive()) {
                    MediaController.userPlayedTheMedia = true
                }
            }

            new == EarPresence.NONE -> {
                pendingResume.remove(mac)?.cancel()
                MediaController.sendPause(force = true, source = session)
                if (disconnectWhenNotWearing) releaseAfter(750, allowQuickReturn = true)
            }
        }

        when {
            new == EarPresence.FULL -> {
                Log.d("AirPodsParser", "User put in all components.")
                MediaController.userPlayedTheMedia = false
                if (old == EarPresence.PARTIAL && MediaController.pausedFor(session)) {
                    val ready = CompletableDeferred(Unit)
                    if (pendingResume.putIfAbsent(mac, ready) == null) resumeWhenReady(ready, false)
                }
            }

            old == EarPresence.FULL -> {
                Log.d("AirPodsParser", "User took one out.")
                MediaController.userPlayedTheMedia = false
                if (new == EarPresence.PARTIAL) {
                    pendingResume.remove(mac)?.cancel()
                    MediaController.sendPause(force = true, source = session)
                }
            }
        }
    }

    private fun processHeartRateSample(heartRateSample: HeartRateSample, interval: Duration, alertThreshold: Int) {
        CoroutineScope(Dispatchers.IO).launch {
            Log.d(TAG, "inserting to local db")
            heartRateRepository.insert(heartRateSample)
        }

        CoroutineScope(Dispatchers.Default).launch {
            val notificationManager = getSystemService(NotificationManager::class.java)

            if (heartRateSample.bpm > alertThreshold) {
                val notification = NotificationCompat.Builder(this@LibrePodsService, "hrm_alert")
                    .setSmallIcon(R.drawable.ic_pulse_alert)
                    .setContentTitle(getString(R.string.high_heart_rate))
                    .setContentText(
                        getString(
                            R.string.high_heart_rate_notification_text,
                            heartRateSample.bpm
                        )
                    )
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setOngoing(true)
                    .build()

                notificationManager.notify(999, notification)
            } else {
                if (notificationManager.activeNotifications.any { it.id == 999 }) {
                    notificationManager.cancel(999)
                }
            }
        }

        CoroutineScope(Dispatchers.IO).launch {
            if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) >= 7) {
                if (checkSelfPermission(HealthPermission.getWritePermission(HeartRateRecord::class)) != PackageManager.PERMISSION_GRANTED) return@launch
                val healthConnectHeartRateSample = HeartRateRecord.Sample(
                    time = heartRateSample.timestamp.toJavaInstant(),
                    beatsPerMinute = heartRateSample.bpm.toLong()
                )

                val zoneOffset =
                    ZoneOffset.systemDefault().rules.getOffset(heartRateSample.timestamp.toJavaInstant())

                val heartRateRecord = HeartRateRecord(
                    startTime = (heartRateSample.timestamp - interval).toJavaInstant(),
                    endTime = heartRateSample.timestamp.toJavaInstant(),
                    startZoneOffset = zoneOffset,
                    endZoneOffset = zoneOffset,
                    samples = listOf(healthConnectHeartRateSample),
                    metadata = androidx.health.connect.client.records.metadata.Metadata.autoRecorded(
                        device = androidx.health.connect.client.records.metadata.Device(type = androidx.health.connect.client.records.metadata.Device.TYPE_HEARABLE)
                    )
                )

                if (healthConnectClient != null) {
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            healthConnectClient!!.insertRecords(listOf(heartRateRecord))
                        } catch (e: Exception) {
                            Log.e(TAG, "Error inserting heart rate record", e)
                        }
                    }
                } else {
                    Log.w(TAG, "Health Connect client not available")
                }
            } else {
                Log.d(TAG, "U SDK Extension <7")
            }
        }
    }
}

// TODO: move out of this file
private fun AppleState.islandBattery(): Int = battery
    .filter { it.component != BatteryComponent.CASE && it.level in 0..100 }
    .minOfOrNull { it.level } ?: 0

private enum class EarPresence { NONE, PARTIAL, FULL }

private fun earPresenceOf(components: Set<DeviceComponentState>): EarPresence {
    if (components.isEmpty()) return EarPresence.NONE
    val inEarCount = components.count { it.status == ComponentStatus.IN_EAR }
    return when (inEarCount) {
        0 -> EarPresence.NONE
        components.size -> EarPresence.FULL
        else -> EarPresence.PARTIAL
    }
}
