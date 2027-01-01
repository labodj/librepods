package me.kavishdevar.librepods.core.devices

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.bluetooth.att.ATTManager
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame
import me.kavishdevar.librepods.core.data.audio.MicrophoneState
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.core.data.recording.RecordingState
import me.kavishdevar.librepods.core.utils.GestureDetector
import me.kavishdevar.librepods.core.utils.HeadTracking
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TAG = "AppleDevice"

@SuppressLint("MissingPermission")
class AppleDevice(
    override val context: Context,
    override val bluetoothAdapter: BluetoothAdapter,
    override val bluetoothDevice: BluetoothDevice,
    currentState: ConnectionState
) : Device<AppleState, AppleSettings, AppleMetadata> {
    override val macAddress = MacAddress(bluetoothDevice.address)
    internal val signal = MutableStateFlow<NearbySignal?>(null)
    val nearbySignal = signal.asStateFlow()
    internal val caseReports = MutableSharedFlow<android.bluetooth.le.ScanResult>(extraBufferCapacity = 8)
    val caseAdvertisements = caseReports.asSharedFlow()
    private val _state = MutableStateFlow(AppleState())
    override val state = _state.asStateFlow()

    private val _settings = MutableStateFlow(AppleSettings())
    override val settings = _settings.asStateFlow()

    private val _metadata = MutableStateFlow(AppleMetadata())
    override val metadata = _metadata.asStateFlow()

    private val _connectionState = MutableStateFlow(currentState)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _manualConnectPending = MutableStateFlow(false)
    val manualConnectPending = _manualConnectPending.asStateFlow()

    private val _events = MutableSharedFlow<AppleEvent>()
    val events = _events.asSharedFlow()

    class RecordingSession(val recording: Recording) {
        internal val queue = Channel<MicrophoneFrame>(256)
        val frames = queue.receiveAsFlow()
    }

    private val sessions = Channel<RecordingSession>(1)
    val recordingSessions = sessions.receiveAsFlow()
    @Volatile private var activeSession: RecordingSession? = null

    private val _connectionNumber = MutableStateFlow(0)
    override val connectionNumber = _connectionNumber.asStateFlow()

    fun loadInitialState(state: AppleState, settings: AppleSettings, metadata: AppleMetadata) {
        _state.value = state
        _settings.value = settings
        _metadata.value = metadata
    }

    // exists because audio processing is done by Service and other parts use Device as source of truth for microphone state and I didn't want to make whole updateState public
    fun updateMicrophoneState(
        recording: Recording,
        transform: (MicrophoneState) -> MicrophoneState
    ) {
        _state.update {
            if (it.recordingState.recording != recording) return@update it
            it.copy(
                microphoneState = transform(it.microphoneState)
            )
        }
    }

    // should use applestate.state which gives the actual state from proximity instead of creating our own ConnectionSTate.AVAILABLE... well
    internal fun updateConnectionState(
        connectionState: ConnectionState
    ) = _connectionState.update { current ->
        // A late BLE callback must not overwrite an in-flight connection.
        if (current == ConnectionState.DISCONNECTED || current == ConnectionState.AVAILABLE) connectionState else current
    }

    internal inline fun updateState(
        transform: (AppleState) -> AppleState
    ) {
        _state.update(transform)
    }

    internal inline fun updateMetadata(
        transform: (AppleMetadata) -> AppleMetadata
    ) {
        _metadata.update(transform)
    }

    fun updateSettings(
        transform: (AppleSettings) -> AppleSettings
    ) {
        _settings.update(transform)
    }

    internal suspend fun emitEvent(event: AppleEvent) {
        _events.emit(event)
    }

    internal fun emitMicrophoneFrame(frame: MicrophoneFrame) {
        val session = activeSession ?: return
        val result = session.queue.trySend(frame)
        if (result.isFailure && !result.isClosed) Log.w(TAG, "Microphone queue full, dropped frame")
    }

    val aacp = AACPManager(this)
    val att = ATTManager(this)
    val headTracking by lazy { HeadTracking() }


    // ik, probably wrong place. TODO
    private val gestureDetector by lazy {
        GestureDetector()
    }

    init {
        updateMetadata {
            it.copy(
                name = bluetoothDevice.alias ?: bluetoothDevice.name ?: "Unknown"
            )
        }
    }

    override fun connect(): Boolean {
        val socket = synchronized(aacp) {
            val state = _connectionState.value
            if (state != ConnectionState.DISCONNECTED && state != ConnectionState.AVAILABLE) {
                return state == ConnectionState.CONNECTED
            }
            _state.update { it.copy(earReportTime = 0L) }
            val channel = aacp.prepareSocket()
            _connectionState.value = if (channel == null) ConnectionState.DISCONNECTED else ConnectionState.CONNECTING
            channel ?: return false
        }

        // A disconnect must be able to close the socket while connect() blocks.
        val success = aacp.connect(socket)
        synchronized(aacp) {
            if (!aacp.ownsSocket(socket) || _connectionState.value != ConnectionState.CONNECTING) return false
            _connectionState.value = if (success) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED
            if (!success) return false
            _connectionNumber.update { it + 1 }
        }

        CoroutineScope(Dispatchers.IO).launch {
            // StateFlow.update can run its transform again if another packet arrives.
            val loudSound = readATTCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION)
            val transparency = readATTCharacteristic(ATTHandle.TRANSPARENCY)
            val hearingAid = readATTCharacteristic(ATTHandle.HEARING_AID)
            _state.update {
                if (!aacp.ownsSocket(socket)) return@update it
                it.copy(
                    loudSoundReductionEnabled = loudSound?.getOrNull(0)?.toInt() == 1,
                    transparencyData = transparency ?: byteArrayOf(),
                    hearingAidData = hearingAid ?: byteArrayOf()
                )
            }
        }

        return true
    }

    override fun disconnect(disconnectBluetooth: Boolean) {
        synchronized(aacp) {
            if (_connectionState.value == ConnectionState.DISCONNECTING) return
            _connectionState.value = ConnectionState.DISCONNECTING
        }
        _state.update {
            it.copy(
                lastDisconnected = System.currentTimeMillis()
            )
        }

        finishRecording()
        aacp.disconnect()
//        att.disconnect()

        if (disconnectBluetooth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            try {
                bluetoothDevice.disconnect()
            } catch (e: Exception) {
                Log.e(TAG, "couldn't disconnect bluetooth device", e)
            }
        }

        _connectionState.update {
            ConnectionState.DISCONNECTED
        }
    }

    fun hasBluetoothAssociation(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) return false
        val manager = context.getSystemService(CompanionDeviceManager::class.java)
        return manager?.myAssociations?.any {
            it.deviceMacAddress?.toString().equals(macAddress.value, true)
        } == true
    }

    fun restoreAudioProfiles(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) return false
        return try {
            hasBluetoothAssociation() && bluetoothDevice.connect() == BluetoothStatusCodes.SUCCESS
        } catch (_: SecurityException) {
            false
        }
    }

    suspend fun connectManually(fallback: (() -> Boolean)? = null) {
        if (!_manualConnectPending.compareAndSet(false, true)) return
        try {
            val request = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN && hasBluetoothAssociation()) {
                { bluetoothDevice.connect() == BluetoothStatusCodes.SUCCESS }
            } else fallback
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
                bluetoothDevice.isConnected(BluetoothDevice.TRANSPORT_BREDR)) {
                // An existing link won't emit another ACL_CONNECTED, even if an audio profile is missing.
                connect()
                request?.invoke()
                return
            }
            if (request != null && requestBluetoothConnection(request)) return
            if (connectionState.value == ConnectionState.AVAILABLE) connect()
        } catch (e: SecurityException) {
            Log.w(TAG, "Bluetooth control unavailable", e)
        } finally {
            _manualConnectPending.value = false
        }
    }

    private suspend fun requestBluetoothConnection(request: () -> Boolean): Boolean {
        val finished = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            // Calls and media can give up several seconds apart.
            private val connecting = mutableSetOf<String>()

            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) != bluetoothDevice) return
                val action = intent.action ?: return
                when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                    BluetoothProfile.STATE_CONNECTING -> connecting.add(action)
                    BluetoothProfile.STATE_CONNECTED -> finished.complete(Unit)
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        if (connecting.remove(action) && connecting.isEmpty()) finished.complete(Unit)
                    }
                }
            }
        }
        val filter = IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED).apply {
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        try {
            if (!request()) return false
            // The ACL receiver starts AACP. Bound cleanup if Android drops a broadcast.
            withTimeoutOrNull(30.seconds) { finished.await() }
            return true
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: ByteArray): Boolean = aacp.sendControlCommand(identifier.value, value)
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Byte): Boolean = aacp.sendControlCommand(identifier.value, value)
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Int): Boolean = aacp.sendControlCommand(identifier.value, value)
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Boolean): Boolean = aacp.sendControlCommand(identifier.value, value)

    suspend fun writeATTCharacteristic(handle: ATTHandle, value: ByteArray): Boolean {
        val success = att.writeCharacteristic(handle, value)
        if (success) {
            when (handle) {
                ATTHandle.LOUD_SOUND_REDUCTION -> _state.update { it.copy(loudSoundReductionEnabled = value.getOrNull(0)?.toInt() == 1) }
                ATTHandle.TRANSPARENCY -> _state.update { it.copy(transparencyData = value) }
                ATTHandle.HEARING_AID -> _state.update { it.copy(hearingAidData = value) }
            }
        }
        return success
    }

    // can't use att notifications; keeping ATT connected causes airpods to disconnect every few seconds for some reason
    // we will poll the characteristic every 1 seconds instead.
    fun observeATTCharacteristic(handle: ATTHandle): Job = CoroutineScope(Dispatchers.IO).launch {
        while (true) {
            val value = readATTCharacteristic(handle)
            if (value != null) {
                when (handle) {
                    ATTHandle.LOUD_SOUND_REDUCTION -> _state.update { it.copy(loudSoundReductionEnabled = value.getOrNull(0)?.toInt() == 1) }
                    ATTHandle.TRANSPARENCY -> _state.update { it.copy(transparencyData = value) }
                    ATTHandle.HEARING_AID -> _state.update { it.copy(hearingAidData = value) }
                }
            }
            delay(1000.milliseconds)
        }
    }

    suspend fun readATTCharacteristic(handle: ATTHandle): ByteArray? = att.readCharacteristic(handle)

    fun requestMicrophoneStream() = aacp.requestMicrophoneStream()
    fun endMicrophoneStream() {
        aacp.endMicrophoneStream()
        reconnectA2dp()
    }

    @Synchronized
    fun startRecording(recording: Recording) {
        if (activeSession != null) return
        val session = RecordingSession(recording)
        if (!sessions.trySend(session).isSuccess) return
        activeSession = session
        updateState { it.copy(recordingState = RecordingState(true, recording)) }
        if (!requestMicrophoneStream()) finishRecording()
    }

    @Synchronized
    private fun finishRecording() {
        val session = activeSession ?: return
        activeSession = null
        session.queue.close()
        updateState { it.copy(recordingState = RecordingState(), microphoneState = MicrophoneState()) }
    }

    @Synchronized
    fun stopRecording(recording: Recording? = null) {
        val session = activeSession ?: return
        if (recording != null && recording != session.recording) return
        finishRecording()
        endMicrophoneStream()
    }

    fun toggleListeningMode(modeBit: Int) {
        val currentByte = state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]?.firstOrNull()?.toInt() ?: return
        val newValue = if ((currentByte and modeBit) != 0) {
            val temp = currentByte and modeBit.inv()
            if (countEnabledModes(temp) >= 2) temp else currentByte
        } else {
            currentByte or modeBit
        }
        setControlCommand(ControlCommandIdentifier.LISTENING_MODE_CONFIGS, newValue)
    }

    fun setLongPressAction(side: String, action: StemAction) {
        _settings.update {
            if (side.lowercase() == "left") it.copy(leftLongPressAction = action) else it.copy(rightLongPressAction = action)
        }
    }

    fun renameDevice(newName: String) {
        aacp.sendRename(newName)
        _metadata.update {
            it.copy(name = newName)
        }
    }

    fun startHeadTracking() {
        val sensorServiceType = when (metadata.value.model) {
            AirPodsModel.AIRPODS_5,
            AirPodsModel.AIRPODS_5_WCC -> {
                SensorServiceType.CMA_COMMAND
            }
            else -> {
                if ((metadata.value.firmwareMajor ?: 8) >= 8) SensorServiceType.DEVMOTION6 else SensorServiceType.ACTIVITY
            }
        }
        aacp.setSensorServiceReportInterval(
            sensorServiceType = sensorServiceType,
            interval = _settings.value.headTrackingInterval
        )
        _state.update {
            it.copy(
                headTrackingState = BuddyState.WAITING
            )
        }
    }

    fun stopHeadTracking() {
        val sensorServiceType = when (metadata.value.model) {
            AirPodsModel.AIRPODS_5,
            AirPodsModel.AIRPODS_5_WCC -> {
                SensorServiceType.DEVMOTION6
            }
            else -> {
                if ((metadata.value.firmwareMajor ?: 8) >= 8) SensorServiceType.DEVMOTION6 else SensorServiceType.ACTIVITY
            }
        }
        aacp.setSensorServiceReportInterval(
            sensorServiceType = sensorServiceType,
            interval = Duration.ZERO
        )
        _state.update {
            it.copy(
                headTrackingState = BuddyState.INACTIVE,
            )
        }
        gestureDetector.stopDetection()
    }

    // The head tracking screen can already be streaming when a call comes in.
    fun detectHeadGestures(callback: (Boolean) -> Unit): (() -> Unit)? {
        val job = gestureDetector.startDetection(headTracking.motionReport, callback) ?: return null
        val startedTracking = state.value.headTrackingState == BuddyState.INACTIVE
        if (startedTracking) startHeadTracking()

        return {
            if (job.isActive) {
                if (startedTracking && connectionState.value == ConnectionState.CONNECTED) stopHeadTracking()
                else gestureDetector.stopDetection()
            }
        }
    }

    fun setHeadGesturesEnabled(enabled: Boolean) {
        _settings.update {
            it.copy(headGesturesEnabled = enabled)
        }
    }

    fun setHeadTrackingInterval(interval: Duration) {
        _settings.update {
            it.copy(headTrackingInterval = interval)
        }
        startHeadTracking()
    }

    fun setPostureAlertEnabled(enabled: Boolean) {
        _settings.update {
            it.copy(postureAlertEnabled = enabled)
        }
    }

    fun setPostureAlertThreshold(threshold: Int) {
        _settings.update {
            it.copy(postureAlertThreshold = threshold)
        }
    }

    fun setCustomEqEnabled(enabled: Boolean) {
        aacp.setCustomEq(_state.value.customEq.copy(state = if(enabled) 2 else 1))
    }

    fun setCustomEq(low: Int, mid: Int, high: Int) {
        require(low in 0..100)
        require(mid in 0..100)
        require(high in 0..100)
        aacp.setCustomEq(_state.value.customEq.copy(low = low, mid = mid, high = high))
    }

    @Synchronized
    fun startHr(): Boolean {
        val success = aacp.setSensorServiceReportInterval(
            sensorServiceType = if ((metadata.value.firmwareMajor ?: 8) >= 9) SensorServiceType.HEARTRATE_COMMAND else SensorServiceType.HEARTRATE,
            interval = 1.seconds
        )
        if (success) {
            _state.update {
                it.copy(
                    hrmState = BuddyState.WAITING,
                    currentHeartRate = null
                )
            }
        }
        return success
    }

    @Synchronized
    fun stopHr(): Boolean {
        val success = aacp.setSensorServiceReportInterval(
            sensorServiceType = if ((metadata.value.firmwareMajor ?: 8) >= 9) SensorServiceType.HEARTRATE_COMMAND else SensorServiceType.HEARTRATE,
            interval = Duration.ZERO
        )
        if (state.value.hrmState != BuddyState.INACTIVE && success) _state.update {
            it.copy(
                hrmState = BuddyState.INACTIVE,
                currentHeartRate = null
            )
        }
        return success
    }

    fun sendRawPacket(data: ByteArray): Boolean = aacp.sendRawPacket(data)

////    private val _cameraAction = MutableStateFlow(
////        sharedPreferences.getString("camera_action", null)
////            ?.let { value -> StemPressType.entries.find { it.name == value } })
////
////    val cameraAction: StateFlow<StemPressType?> = _cameraAction
////
////    fun setCameraAction(action: StemPressType?) {
////        sharedPreferences.edit {
////            if (action == null) remove("camera_action")
////            else putString("camera_action", action.name)
////        }
////        _cameraAction.value = action
////    }

}

private fun countEnabledModes(byteValue: Int): Int {
    var count = 0
    if ((byteValue and 0x01) != 0) count++
    if ((byteValue and 0x02) != 0) count++
    if ((byteValue and 0x04) != 0) count++
    if ((byteValue and 0x08) != 0) count++
    return count
}
