package com.solomonprime.edge.s6

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * SolomonPrime Edge Node v0.2.0-api24 (@tactical_cyan_hud).
 * Runs natively on both Samsung Galaxy S6 (API 24: IR blaster, Barometer, Optical HRM, NFC, AMOLED)
 * and ASUS ZenFone 5Z (API 29: 5.7GB RAM, 1080x2246 IPS LCD Kiosk, 5GHz Wi-Fi, NFC, BLE, 47 sensors).
 * Palette: obsidian #060B12, slate glass #0D1924, cyan #00E5FF, steel #5B738C, mint #5CC896.
 */
class MainActivity : Activity() {
    companion object {
        private const val REQ_PERMS = 2402
        private const val REQ_CAMERA_SNAPSHOT = 2403
        private const val COLOR_OBSIDIAN = "#060B12"
        private const val COLOR_SLATE = "#0D1924"
        private const val COLOR_CYAN = "#00E5FF"
        private const val COLOR_STEEL = "#5B738C"
        private const val COLOR_MINT = "#5CC896"
        private const val COLOR_AMBER = "#FFB020"
        private const val COLOR_CRIMSON = "#FF3B5C"
        private const val COLOR_TEXT = "#E6F1FF"
    }

    private lateinit var rootContainer: LinearLayout
    private lateinit var statusBadge: TextView
    private lateinit var voiceStateView: TextView
    private lateinit var voiceLogView: TextView
    private lateinit var telemetryReadout: TextView
    private lateinit var hardwareStatusView: TextView
    private lateinit var serviceToggleBtn: Button
    private lateinit var pttBtn: Button
    private lateinit var irStatusView: TextView
    private lateinit var textPromptInput: EditText

    private lateinit var irController: S6IrBlasterController
    private lateinit var voiceController: VoiceCommsController
    private lateinit var bleScanner: BleUniversalEdgeScanner
    private var bleSummaryView: TextView? = null
    private var bleListContainer: LinearLayout? = null
    private var bleGattView: TextView? = null
    private var bleAliasInput: EditText? = null
    private var bleScanBtn: Button? = null
    private var localCollector: HardwareSensorsCollector? = null
    private var nfcAdapter: NfcAdapter? = null
    private var irArmed: Boolean = false
    private var irReviewNoteInput: EditText? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private var pixelShiftStep = 0
    private var lastUserTranscript = ""
    private var lastAssistantReply = "Tap PUSH TO TALK or type a command below."

    private val uiRefreshTask = object : Runnable {
        override fun run() {
            refreshAllLivePanels()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val pixelShiftTask = object : Runnable {
        override fun run() {
            val offsets = arrayOf(Pair(0f, 0f), Pair(2f, 0f), Pair(2f, 2f), Pair(0f, 2f), Pair(-2f, 0f))
            val (dx, dy) = offsets[pixelShiftStep % offsets.size]
            rootContainer.translationX = dx
            rootContainer.translationY = dy
            pixelShiftStep++
            uiHandler.postDelayed(this, 60_000L)
        }
    }

    private fun activeCollector(): HardwareSensorsCollector {
        val shared = S6EdgeTelemetryAgent.sharedCollector
        if (shared != null) return shared
        return localCollector ?: HardwareSensorsCollector(this).also {
            it.start()
            localCollector = it
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        irController = S6IrBlasterController(this)
        bleScanner = BleUniversalEdgeScanner(this)
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)

        voiceController = VoiceCommsController(
            context = this,
            onStateChanged = { state, detail ->
                updateVoiceStateBadge(state, detail)
            },
            onTranscriptUpdate = { userText, replyText ->
                lastUserTranscript = userText
                lastAssistantReply = replyText
                renderVoiceConsole()
            },
        ).also { it.initialize() }

        buildTacticalHudLayout()
        requestNeededRuntimePermissions()
        if (!S6EdgeTelemetryAgent.currentStatus.serviceRunning) {
            try {
                S6EdgeTelemetryAgent.startService(this)
            } catch (_: Exception) {
                activeCollector()
            }
        }
        handleNfcIntent(intent)
        refreshTelemetryUi()
    }

    override fun onResume() {
        super.onResume()
        enableNfcForegroundDispatch()
        uiHandler.post(uiRefreshTask)
        uiHandler.postDelayed(pixelShiftTask, 60_000L)
    }

    private fun refreshAllLivePanels() {
        refreshTelemetryUi()
        refreshBleUi()
    }

    override fun onPause() {
        uiHandler.removeCallbacks(uiRefreshTask)
        uiHandler.removeCallbacks(pixelShiftTask)
        disableNfcForegroundDispatch()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleNfcIntent(intent)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(uiRefreshTask)
        uiHandler.removeCallbacks(pixelShiftTask)
        bleScanner.stopScan()
        bleScanner.disconnectGatt()
        voiceController.destroy()
        localCollector?.stop()
        localCollector = null
        super.onDestroy()
    }

    private fun buildTacticalHudLayout() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(COLOR_OBSIDIAN))
        }
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 64)
        }

        // --- Header ---
        val title = TextView(this).apply {
            text = "SOLOMONPRIME // EDGE NODE v0.2"
            textSize = 20f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor(COLOR_CYAN))
            letterSpacing = 0.1f
        }
        statusBadge = TextView(this).apply {
            text = "ONLINE // FULL HARDWARE + VOICE COMMS"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_MINT))
            setPadding(0, 6, 0, 20)
        }
        rootContainer.addView(title)
        rootContainer.addView(statusBadge)

        // --- Card 1: Two-Way Voice Comms ---
        rootContainer.addView(buildVoiceCommsCard())

        // --- Card 2: Live Hardware Telemetry & Background Service ---
        rootContainer.addView(buildTelemetryCard())

        // --- Card 3: Hardware Action Deck (HUD Kiosk, Opt-in Peripherals, NFC, Camera, Torch) ---
        rootContainer.addView(buildHardwareDeckCard())

        // --- Card 4: Galaxy S6 IR Blaster TV Control (dynamically shown when verified) ---
        if (irController.hasVerifiedIrEmitter()) {
            rootContainer.addView(buildIrBlasterCard())
        }

        // --- Card 5: Universal BLE Signal Scanner, Metadata Contact Mapper & GATT Inspector ---
        rootContainer.addView(buildUniversalBleCard())

        scroll.addView(rootContainer)
        setContentView(scroll)
    }

    private fun buildUniversalBleCard(): LinearLayout {
        val card = makeCard("UNIVERSAL BLE SIGNALS // CONTACT MAPPER & GATT")
        val summary = TextView(this).apply {
            text = "STANDBY — TAP START BLE SCAN TO DISCOVER ALL CONNECTABLE & BEACON SIGNALS"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_CYAN))
            setPadding(0, 4, 0, 10)
        }
        bleSummaryView = summary
        card.addView(summary)

        val scanBtn = makeButton("START UNIVERSAL BLE SCAN", COLOR_CYAN).apply {
            setOnClickListener {
                if (bleScanner.scanning) {
                    bleScanner.stopScan()
                } else {
                    bleScanner.startScan()
                }
                refreshBleUi()
            }
        }
        bleScanBtn = scanBtn
        card.addView(scanBtn)

        val gattTv = TextView(this).apply {
            text = "GATT INSPECTOR: STANDBY"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_MINT))
            setPadding(0, 12, 0, 8)
        }
        bleGattView = gattTv
        card.addView(gattTv)

        val aliasInput = EditText(this).apply {
            hint = "Map active BLE device to local Contact / Owner..."
            setHintTextColor(Color.parseColor(COLOR_STEEL))
            setTextColor(Color.parseColor(COLOR_TEXT))
            textSize = 12f
            typeface = Typeface.MONOSPACE
        }
        bleAliasInput = aliasInput
        card.addView(aliasInput)

        val saveAliasBtn = makeButton("SAVE LOCAL CONTACT MAPPING", COLOR_MINT).apply {
            setOnClickListener {
                val addr = bleScanner.gattSnapshot.deviceAddress
                if (addr.isNotBlank()) {
                    bleScanner.saveContactAlias(addr, aliasInput.text.toString())
                    refreshBleUi()
                }
            }
        }
        card.addView(saveAliasBtn)

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 0)
        }
        bleListContainer = listBox
        card.addView(listBox)
        return card
    }

    private fun refreshBleUi() {
        val signals = bleScanner.snapshotSignals()
        val connectable = signals.count { it.isConnectable }
        bleScanBtn?.text = if (bleScanner.scanning) "STOP BLE SCAN (ACTIVE)" else "START UNIVERSAL BLE SCAN"
        bleSummaryView?.text = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            "BLE SIGNALS: ${signals.size} TOTAL / CONNECTABILITY UNKNOWN"
        } else {
            "BLE SIGNALS: $connectable CONNECTABLE / ${signals.size} TOTAL"
        }

        val g = bleScanner.gattSnapshot
        bleGattView?.text = buildString {
            appendLine("GATT : ${g.deviceLabel} // ${g.status}")
            if (g.manufacturer != null || g.model != null) {
                appendLine("INFO : ${g.manufacturer ?: "-"} | ${g.model ?: "-"} | fw=${g.firmware ?: "-"}")
            }
            if (g.heartRateBpm != null || g.batteryPct != null) {
                append("BIO  : HR=${g.heartRateBpm?.let { "$it BPM" } ?: "-"} | BAT=${g.batteryPct?.let { "$it%" } ?: "-"}")
            }
        }.trim()

        val box = bleListContainer ?: return
        box.removeAllViews()
        for (sig in signals.take(12)) {
            val row = TextView(this).apply {
                val tag = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) "[CONNECTABILITY UNKNOWN]" else if (sig.isConnectable) "[GATT]" else "[BEACON]"
                val contact = EdgeBleMetadataMapper.contactDisplayLabel(sig.matchedContact, sig.matchReason)
                val meta = listOfNotNull(sig.category, sig.manufacturerName, sig.serviceLabels.joinToString(",").takeIf { it.isNotBlank() }).joinToString(" · ")
                text = "${sig.name} $tag ${sig.rssiDbm}dBm\n  $meta\n  $contact"
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor(if (sig.matchReason == "LOCAL_ALIAS") COLOR_MINT else if (sig.isConnectable) COLOR_CYAN else COLOR_TEXT))
                setPadding(12, 8, 12, 8)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(COLOR_OBSIDIAN))
                    setStroke(1, Color.parseColor(if (sig.isConnectable) COLOR_CYAN else COLOR_STEEL))
                    cornerRadius = 4f
                }
                if (sig.isConnectable) {
                    setOnClickListener {
                        bleScanner.inspectGatt(sig.address, sig.name)
                        refreshBleUi()
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 6 }
            box.addView(row, lp)
        }
    }

    private fun buildVoiceCommsCard(): LinearLayout {
        val card = makeCard("TWO-WAY VOICE COMMS // STT + FALCOR TTS")

        voiceStateView = TextView(this).apply {
            text = "VOICE STATE: IDLE // READY"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_MINT))
            setPadding(0, 4, 0, 14)
        }
        card.addView(voiceStateView)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        pttBtn = makeButton("PUSH TO TALK", COLOR_CYAN).apply {
            setOnClickListener {
                val cfg = EdgeEnrollmentConfig.load(this@MainActivity)
                val collector = activeCollector()
                collector.vibratePulse(30L)
                voiceController.startPushToTalk(
                    cfg = cfg,
                    sensorSummary = buildCompactSensorBrief(collector.snapshot()),
                    beforeMicOpen = {
                        // Release AudioRecord if ambient dB meter was active so STT owns the mic cleanly
                        if (collector.ambientDbEnabled) {
                            collector.setAmbientDbEnabled(false)
                        }
                    },
                )
            }
        }
        val bargeInBtn = makeButton("STOP / BARGE-IN", COLOR_CRIMSON).apply {
            setOnClickListener {
                activeCollector().vibratePulse(45L)
                voiceController.bargeIn()
            }
        }
        btnRow.addView(
            pttBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                rightMargin = 12
            },
        )
        btnRow.addView(
            bargeInBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f),
        )
        card.addView(btnRow)

        val muteSwitch = makeToggleRow("MUTE SPOKEN TTS REPLY", false) { checked ->
            voiceController.ttsMuted = checked
            if (checked) voiceController.bargeIn()
        }
        card.addView(muteSwitch)

        // Quick text fallback row (also speaks SolomonPrime's reply via TTS!)
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8, 0, 12)
        }
        textPromptInput = EditText(this).apply {
            hint = "Type or speak command to SolomonPrime..."
            setHintTextColor(Color.parseColor(COLOR_STEEL))
            setTextColor(Color.parseColor(COLOR_TEXT))
            textSize = 13f
            typeface = Typeface.MONOSPACE
            background = GradientDrawable().apply {
                setColor(Color.parseColor(COLOR_OBSIDIAN))
                setStroke(2, Color.parseColor(COLOR_STEEL))
                cornerRadius = 10f
            }
            setPadding(20, 16, 20, 16)
            isSingleLine = true
        }
        val sendBtn = makeButton("SEND", COLOR_CYAN).apply {
            setOnClickListener {
                val msg = textPromptInput.text.toString().trim()
                if (msg.isNotEmpty()) {
                    textPromptInput.setText("")
                    val cfg = EdgeEnrollmentConfig.load(this@MainActivity)
                    val collector = activeCollector()
                    collector.vibratePulse(25L)
                    voiceController.sendUtterance(msg, cfg, buildCompactSensorBrief(collector.snapshot()))
                }
            }
        }
        inputRow.addView(
            textPromptInput,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 10
            },
        )
        inputRow.addView(
            sendBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        card.addView(inputRow)

        voiceLogView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_TEXT))
            setBackgroundColor(Color.parseColor(COLOR_OBSIDIAN))
            setPadding(20, 16, 20, 16)
            setLineSpacing(4f, 1.1f)
        }
        renderVoiceConsole()
        card.addView(voiceLogView)
        return card
    }

    private fun buildTelemetryCard(): LinearLayout {
        val card = makeCard("LIVE HARDWARE SENSORS & TELEMETRY")

        telemetryReadout = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_TEXT))
            setLineSpacing(5f, 1.1f)
            setPadding(0, 4, 0, 16)
        }
        card.addView(telemetryReadout)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        serviceToggleBtn = makeButton("BACKGROUND SERVICE: ON", COLOR_MINT).apply {
            setOnClickListener {
                if (S6EdgeTelemetryAgent.currentStatus.serviceRunning) {
                    S6EdgeTelemetryAgent.stopService(this@MainActivity)
                } else {
                    S6EdgeTelemetryAgent.startService(this@MainActivity)
                }
                uiHandler.postDelayed({ refreshTelemetryUi() }, 300L)
            }
        }
        val refreshBtn = makeButton("REFRESH", COLOR_CYAN).apply {
            setOnClickListener { refreshTelemetryUi() }
        }
        row.addView(
            serviceToggleBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f).apply {
                rightMargin = 12
            },
        )
        row.addView(
            refreshBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f),
        )
        card.addView(row)
        return card
    }

    private fun buildHardwareDeckCard(): LinearLayout {
        val card = makeCard("HARDWARE DECK // KIOSK, OPT-IN SENSORS & NFC")
        val collector = activeCollector()

        val kioskBtn = makeButton("LAUNCH FULL-SCREEN TACTICAL WEB HUD KIOSK", COLOR_CYAN).apply {
            setOnClickListener {
                collector.vibratePulse(25L)
                startActivity(Intent(this@MainActivity, HudKioskActivity::class.java))
            }
        }
        card.addView(
            kioskBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = 14 },
        )

        card.addView(
            makeToggleRow("OPT-IN AMBIENT dB MIC METER (OFF DEFAULT)", false) { checked ->
                val ok = activeCollector().setAmbientDbEnabled(checked)
                updateHardwareStatus(if (checked && !ok) "Grant RECORD_AUDIO to enable ambient dB." else "Ambient dB: ${if (ok) "ACTIVE" else "OFF"}")
            },
        )

        if (collector.hasBle) {
            card.addView(
                makeToggleRow("OPT-IN BLE PROXIMITY SCANNER (OFF DEFAULT)", false) { checked ->
                    val ok = activeCollector().setBleScanEnabled(checked)
                    updateHardwareStatus(if (checked && !ok) "Enable Bluetooth + Location for BLE scan." else "BLE scan: ${if (ok) "ACTIVE" else "OFF"}")
                },
            )
        }

        if (collector.hasHeartRate) {
            card.addView(
                makeToggleRow("OPT-IN OPTICAL HEART RATE SENSOR (S6 MAX86900)", false) { checked ->
                    val ok = activeCollector().setHeartRateEnabled(checked)
                    updateHardwareStatus(if (checked && !ok) "Grant BODY_SENSORS for optical HRM." else "Optical HRM: ${if (ok) "ACTIVE" else "OFF"}")
                },
            )
        }

        if (collector.hasTorch) {
            card.addView(
                makeToggleRow("REAR FLASHLIGHT / TACTICAL TORCH LED", false) { checked ->
                    val ok = activeCollector().setTorchEnabled(checked)
                    updateHardwareStatus("Torch LED: ${if (checked && ok) "ON" else "OFF"}")
                },
            )
        }

        val camBtn = makeButton("OPT-IN CAMERA SNAPSHOT (EXPLICIT TAP ONLY)", COLOR_AMBER).apply {
            setOnClickListener { launchExplicitCameraSnapshot() }
        }
        card.addView(
            camBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 10; bottomMargin = 10 },
        )

        hardwareStatusView = TextView(this).apply {
            text = buildString {
                append("NFC READER : ")
                append(if (nfcAdapter != null) "ARMED (TAP TAG TO BACK OF PHONE)" else "NOT PRESENT")
            }
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_STEEL))
        }
        card.addView(hardwareStatusView)
        return card
    }

    private fun buildIrBlasterCard(): LinearLayout {
        val card = makeCard("GALAXY S6 IR BLASTER // ROKU & TV REMOTE")

        card.addView(
            makeToggleRow("ARM IR TRANSMITTER (APPROVAL-GATED)", false) { checked ->
                irArmed = checked
                irStatusView.text = if (checked) {
                    "IR ARMED — AIM TOP OF S6 AT TV & TAP PRESET"
                } else {
                    "IR DISARMED (SAFE DEFAULT)"
                }
                irStatusView.setTextColor(Color.parseColor(if (checked) COLOR_AMBER else COLOR_STEEL))
            },
        )

        val noteInput = EditText(this).apply {
            setText("Operator local TV control")
            hint = "Required approval review note..."
            setHintTextColor(Color.parseColor(COLOR_STEEL))
            setTextColor(Color.parseColor(COLOR_TEXT))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            background = GradientDrawable().apply {
                setColor(Color.parseColor(COLOR_OBSIDIAN))
                setStroke(2, Color.parseColor(COLOR_STEEL))
                cornerRadius = 8f
            }
            setPadding(16, 12, 16, 12)
            isSingleLine = true
        }
        irReviewNoteInput = noteInput
        card.addView(
            noteInput,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = 6; bottomMargin = 12 },
        )

        val presets = S6IrBlasterController.ROKU_TV_PRESETS
        var i = 0
        while (i < presets.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, 10)
            }
            for (col in 0 until 2) {
                if (i + col < presets.size) {
                    val preset = presets[i + col]
                    val btn = makeButton(preset.label, COLOR_CYAN).apply {
                        setOnClickListener { fireIrPreset(preset) }
                    }
                    row.addView(
                        btn,
                        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (col == 0) rightMargin = 10
                        },
                    )
                }
            }
            card.addView(row)
            i += 2
        }

        irStatusView = TextView(this).apply {
            text = "IR DISARMED (SAFE DEFAULT)"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_STEEL))
        }
        card.addView(irStatusView)
        return card
    }

    private fun fireIrPreset(preset: S6IrBlasterController.IrPreset) {
        if (!irArmed) {
            irStatusView.text = "BLOCKED: Toggle ARM IR TRANSMITTER first."
            irStatusView.setTextColor(Color.parseColor(COLOR_CRIMSON))
            return
        }
        val note = irReviewNoteInput?.text?.toString()?.trim().orEmpty()
        if (note.isBlank()) {
            irStatusView.text = "BLOCKED: Non-empty review note required."
            irStatusView.setTextColor(Color.parseColor(COLOR_CRIMSON))
            return
        }
        try {
            val approvalId = "local-op-ir-${System.currentTimeMillis() / 1000}"
            irController.transmitNamedPreset(preset, approvalId, note)
            activeCollector().vibratePulse(40L)
            irStatusView.text = "TRANSMITTED ${preset.label} (38kHz NEC, ${preset.patternMicros.size} pulses)"
            irStatusView.setTextColor(Color.parseColor(COLOR_MINT))
        } catch (e: Exception) {
            irStatusView.text = "IR ERROR: ${e.message}"
            irStatusView.setTextColor(Color.parseColor(COLOR_CRIMSON))
        }
    }

    private fun launchExplicitCameraSnapshot() {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        if (intent.resolveActivity(packageManager) != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_CAMERA_SNAPSHOT)
        } else {
            updateHardwareStatus("No camera capture handler available on device.")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAMERA_SNAPSHOT && resultCode == RESULT_OK) {
            @Suppress("DEPRECATION")
            val bmp = data?.extras?.get("data") as? Bitmap
            if (bmp != null) {
                val snapDir = File(getExternalFilesDir(null), "snapshots").apply { mkdirs() }
                val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.format(Date())
                val outFile = File(snapDir, "edge-snap-$ts.png")
                FileOutputStream(outFile).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 90, fos)
                }
                val summary = "${bmp.width}x${bmp.height} @ ${ts}Z"
                activeCollector().lastSnapshotSummary = summary
                updateHardwareStatus("OPT-IN SNAPSHOT SAVED: $summary")
            }
        }
    }

    private fun enableNfcForegroundDispatch() {
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) return
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            piFlags,
        )
        try {
            adapter.enableForegroundDispatch(this, pi, null, null)
        } catch (_: Exception) {
        }
    }

    private fun disableNfcForegroundDispatch() {
        try {
            nfcAdapter?.disableForegroundDispatch(this)
        } catch (_: Exception) {
        }
    }

    private fun handleNfcIntent(intent: Intent) {
        val action = intent.action ?: return
        if (action == NfcAdapter.ACTION_TAG_DISCOVERED ||
            action == NfcAdapter.ACTION_NDEF_DISCOVERED ||
            action == NfcAdapter.ACTION_TECH_DISCOVERED
        ) {
            @Suppress("DEPRECATION")
            val tag = intent.getParcelableExtra<Tag>(NfcAdapter.EXTRA_TAG) ?: return
            val uidHex = tag.id?.joinToString("") { "%02X".format(it) }?.take(16) ?: "UNKNOWN"
            @Suppress("DEPRECATION")
            val rawMsgs = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
            val ndefText = (rawMsgs?.firstOrNull() as? NdefMessage)
                ?.records?.firstOrNull()?.payload?.let { bytes ->
                    if (bytes.size > 3) String(bytes, 3, bytes.size - 3, Charsets.UTF_8) else ""
                }.orEmpty().take(48)
            val summary = if (ndefText.isNotBlank()) "UID:$uidHex ($ndefText)" else "UID:$uidHex"
            activeCollector().lastNfcTagSummary = summary
            activeCollector().vibratePulse(50L)
            updateHardwareStatus("NFC TAG READ: $summary")
        }
    }

    private fun refreshTelemetryUi() {
        val cfg = EdgeEnrollmentConfig.load(this)
        val snap = activeCollector().snapshot()
        val svc = S6EdgeTelemetryAgent.currentStatus
        val hasIr = irController.hasVerifiedIrEmitter()

        val tempFlag = if (snap.batteryTempC >= cfg.batteryTempAlertC) "ALERT >=${cfg.batteryTempAlertC}C" else "NOMINAL"
        val bandLabel = when {
            snap.wifiFreqMhz == null -> "N/A"
            snap.wifiFreqMhz >= 5000 -> "5GHz (${snap.wifiFreqMhz}MHz)"
            else -> "2.4GHz (${snap.wifiFreqMhz}MHz)"
        }
        val baroText = snap.barometerHpa?.let { String.format(Locale.US, "%.2f hPa", it) } ?: "N/A"
        val luxText = snap.ambientLux?.let { String.format(Locale.US, "%.1f lux", it) } ?: "N/A"
        val proxText = snap.proximityCm?.let { String.format(Locale.US, "%.1f cm", it) } ?: "N/A"
        val vibText = String.format(Locale.US, "%.3f g", snap.vibrationSpikeG)
        val hrmText = when {
            !snap.hasHeartRate -> "NOT PRESENT"
            !snap.hrmEnabled -> "OPT-IN OFF"
            snap.heartRateBpm != null -> String.format(Locale.US, "%.0f BPM", snap.heartRateBpm)
            else -> "READING..."
        }
        val dbText = if (snap.ambientDbEnabled && snap.ambientDb != null) {
            String.format(Locale.US, "%.1f dB", snap.ambientDb)
        } else {
            "OPT-IN OFF"
        }

        statusBadge.text = buildString {
            append(if (cfg.isActive) "TRUSTED [${cfg.deviceId}]" else "STATE [${cfg.state.uppercase()}]")
            append(" // API ${Build.VERSION.SDK_INT} // ${Build.MODEL}")
        }
        statusBadge.setTextColor(Color.parseColor(if (cfg.isActive) COLOR_MINT else COLOR_AMBER))

        serviceToggleBtn.text = if (svc.serviceRunning) "BG SERVICE: RUNNING" else "START BG SERVICE"
        telemetryReadout.text = buildString {
            appendLine("DEVICE / ROLE : ${cfg.deviceId} (${cfg.role})")
            appendLine("TRUST / CERT  : ${cfg.state.uppercase()} | ${cfg.shortFingerprint}")
            appendLine("CA / TLS      : ${if (cfg.caCertFile != null) "STAGED" else "MISSING"} | ${cfg.tlsMaxVersion}")
            appendLine("BG SYNC       : ${svc.lastResult} (ok=${svc.syncCount}, @${svc.lastSyncUtc})")
            appendLine("VOICE LINK    : ${if (cfg.chatEndpoint.isNotBlank()) "CONFIGURED" else "UNCONFIGURED"} | STT=${if (voiceController.isSpeechRecognitionAvailable()) "OK" else "TEXT_ONLY"}")
            appendLine("----------------------------------------")
            appendLine("BATTERY       : ${snap.batteryPct}% | ${snap.batteryVoltageMv}mV | ${snap.batteryTempC}C [$tempFlag]")
            appendLine("WIFI RADIO    : ${snap.wifiRssiDbm ?: "--"} dBm | $bandLabel | ${snap.wifiLinkMbps ?: "--"}Mbps | APs=${snap.wifiApCount}")
            appendLine("MOTION / VIB  : peak=$vibText | steps=${snap.stepCount ?: "--"} | sensors=${snap.totalSensorsCount}")
            appendLine("ENVIRONMENT   : baro=$baroText | light=$luxText | prox=$proxText")
            appendLine("BIOMETRIC/RF  : HRM=$hrmText | BLE=${if (snap.bleScanEnabled) "${snap.bleBeaconCount} beacons" else "OPT-IN OFF"} | dB=$dbText")
            appendLine("PERIPHERALS   : IR=${if (hasIr) "VERIFIED" else "NONE"} | NFC=${if (snap.hasNfc) "READY" else "NONE"} | TORCH=${if (snap.torchEnabled) "ON" else "OFF"}")
            if (!snap.lastNfcTagSummary.isNullOrBlank()) {
                appendLine("LAST NFC TAG  : ${snap.lastNfcTagSummary}")
            }
            if (!snap.lastSnapshotSummary.isNullOrBlank()) {
                appendLine("LAST SNAPSHOT : ${snap.lastSnapshotSummary}")
            }
            if (cfg.loadError != null) {
                append("CONFIG NOTE   : ${cfg.loadError}")
            }
        }
    }

    private fun buildCompactSensorBrief(snap: HardwareSensorsCollector.Snapshot): String = buildString {
        append("battery=${snap.batteryPct}% (${snap.batteryTempC}C)")
        snap.barometerHpa?.let { append(", barometer=${String.format(Locale.US, "%.1f", it)}hPa") }
        snap.ambientLux?.let { append(", light=${String.format(Locale.US, "%.0f", it)}lux") }
        snap.wifiRssiDbm?.let { append(", wifi_rssi=${it}dBm") }
        if (snap.bleScanEnabled) append(", ble_beacons=${snap.bleBeaconCount}")
        if (snap.ambientDbEnabled && snap.ambientDb != null) {
            append(", ambient_db=${String.format(Locale.US, "%.0f", snap.ambientDb)}")
        }
        snap.lastNfcTagSummary?.let { append(", last_nfc=$it") }
    }

    private fun updateVoiceStateBadge(state: VoiceCommsController.VoiceState, detail: String) {
        val color = when (state) {
            VoiceCommsController.VoiceState.IDLE -> COLOR_MINT
            VoiceCommsController.VoiceState.LISTENING,
            VoiceCommsController.VoiceState.THINKING,
            VoiceCommsController.VoiceState.SPEAKING -> COLOR_CYAN
            VoiceCommsController.VoiceState.BARGE_IN -> COLOR_AMBER
            VoiceCommsController.VoiceState.ERROR -> COLOR_CRIMSON
        }
        voiceStateView.text = "VOICE STATE: ${state.name} // $detail"
        voiceStateView.setTextColor(Color.parseColor(color))
        pttBtn.text = if (state == VoiceCommsController.VoiceState.LISTENING) "LISTENING..." else "PUSH TO TALK"
    }

    private fun renderVoiceConsole() {
        voiceLogView.text = buildString {
            if (lastUserTranscript.isNotBlank()) {
                appendLine("OPERATOR : $lastUserTranscript")
            }
            append("FALCOR   : $lastAssistantReply")
        }
    }

    private fun updateHardwareStatus(message: String) {
        hardwareStatusView.text = message
        hardwareStatusView.setTextColor(Color.parseColor(COLOR_CYAN))
    }

    private fun requestNeededRuntimePermissions() {
        val wanted = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.BODY_SENSORS,
            Manifest.permission.READ_CONTACTS,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            wanted.add(Manifest.permission.BLUETOOTH_SCAN)
            wanted.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        }
    }

    private fun makeCard(headerText: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor(COLOR_SLATE))
                setStroke(2, Color.parseColor(COLOR_STEEL))
                cornerRadius = 14f
            }
            setPadding(28, 24, 28, 24)
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = 20 }
        card.layoutParams = lp

        val header = TextView(this).apply {
            text = headerText
            textSize = 13f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor(COLOR_CYAN))
            letterSpacing = 0.08f
            setPadding(0, 0, 0, 12)
        }
        card.addView(header)
        return card
    }

    private fun makeButton(label: String, borderHex: String): Button = Button(this).apply {
        text = label
        textSize = 12f
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        setTextColor(Color.parseColor(borderHex))
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            setColor(Color.parseColor(COLOR_OBSIDIAN))
            setStroke(3, Color.parseColor(borderHex))
            cornerRadius = 10f
        }
        setPadding(16, 18, 16, 18)
    }

    private fun makeToggleRow(
        label: String,
        initial: Boolean,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(COLOR_TEXT))
        }
        val sw = Switch(this).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        return row
    }
}
