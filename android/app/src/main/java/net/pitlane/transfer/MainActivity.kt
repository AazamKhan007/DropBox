package net.pitlane.transfer

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.wifi.WifiManager
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.common.BitMatrix
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val accent = Color.rgb(255, 74, 54)
    private val white = Color.rgb(244, 243, 241)
    private val muted = Color.rgb(166, 169, 176)
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var sendTab: Button
    private lateinit var receiveTab: Button
    private lateinit var sendPanel: LinearLayout
    private lateinit var receivePanel: LinearLayout
    private lateinit var fileLabel: TextView
    private lateinit var inviteInput: EditText
    private lateinit var inviteNote: TextView
    private lateinit var scannerPanel: LinearLayout
    private lateinit var scannerView: QrScannerView
    private lateinit var scannerHint: TextView
    private lateinit var openWebRoom: Button
    private var webRoomUrl: String? = null
    private var scannerOpen = false
    private lateinit var status: TextView
    private lateinit var peakLabel: TextView
    private lateinit var bytesLabel: TextView
    private lateinit var invitationBox: LinearLayout
    private lateinit var invitationText: TextView
    private lateinit var invitationQr: ImageView
    private lateinit var addresses: Spinner
    private lateinit var connectionSettings: LinearLayout
    private lateinit var connectionNote: TextView
    private lateinit var hotspotButton: Button
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private var hotspotStarting = false
    private var discovery: PeerDiscovery? = null
    private var discoveryLock: WifiManager.MulticastLock? = null
    private lateinit var nearbyNote: TextView
    private var hotspotBaseline = emptySet<String>()
    private var usbBaseline = emptySet<String>()
    private lateinit var cancel: Button
    private lateinit var save: Button
    private lateinit var progress: ProgressBar
    private lateinit var gauge: SpeedGauge
    private val controls = mutableListOf<View>()
    private var ips = emptyList<String>()
    private var usbMode = false
    private var selected: Uri? = null
    private var received: File? = null
    private var invitation = ""
    private var engine: TransferEngine? = null
    @Volatile private var generation = 0
    private var busy = false
    private var previousBytes = 0L
    private var previousTime = 0L
    private var peak = 0.0
    private var lastUpdate = 0L
    private var lastSample: Long? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.rgb(16,17,20)); isFillViewport = true }
        val root = column().apply { setPadding(dp(22), dp(22), dp(22), dp(24)) }
        scroll.addView(root)
        root.addView(label("///  PITLANE", 26, true).apply { setTextColor(accent) })
        root.addView(label("Local file transfer", 13).apply { setTextColor(muted) })
        root.addView(label("File transfer.", 38, true).apply { setPadding(0, dp(22), 0, dp(12)) })
        val tabs = LinearLayout(this)
        sendTab = button("Send") { showMode(true) }
        receiveTab = button("Receive") { showMode(false) }
        tabs.addView(sendTab, LinearLayout.LayoutParams(0, dp(52), 1f))
        tabs.addView(receiveTab, LinearLayout.LayoutParams(0, dp(52), 1f))
        root.addView(tabs)
        controls.addAll(listOf(sendTab, receiveTab))
        val connectionCard = card()
        connectionCard.addView(label("Connect your devices", 17, true))
        connectionNote = label("Same Wi-Fi: connect both devices, then tap Receive on the other device.", 14).apply { setTextColor(muted) }
        connectionCard.addView(connectionNote)
        val sameWifi = button("Same Wi-Fi  ·  Refresh") { usbMode = false; loadAddresses(); connectionNote.text = "Same Wi-Fi: connect both devices, then tap Receive on the other device." }
        connectionCard.addView(sameWifi)
        hotspotButton = button("No Wi-Fi? Start phone hotspot") { startHotspot() }
        connectionCard.addView(hotspotButton)
        val usbCable = button("USB cable  ·  Set up tethering") { openUsbSettings() }
        connectionCard.addView(usbCable)
        controls.addAll(listOf(sameWifi, hotspotButton, usbCable))
        nearbyNote = label("Nearby devices have not been checked.", 14).apply { setTextColor(muted) }
        connectionCard.addView(button("Find nearby Pitlane devices") {
            nearbyNote.text = "Looking for Pitlane devices…"
            discovery?.find { peers -> runOnUiThread {
                nearbyNote.text = if (peers.isEmpty()) "No Pitlane device found. Check the connection or pair by QR."
                    else "Nearby: ${peers.joinToString()}. Pair by scanning the receiver QR."
            } } ?: run { nearbyNote.text = "Discovery unavailable. Pair by QR." }
        })
        connectionCard.addView(nearbyNote)
        root.addView(connectionCard)
        sendPanel = card()
        fileLabel = label("No file selected", 14)
        sendPanel.addView(fileLabel)
        val choose = button("Choose file") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, 1)
        }
        controls.add(choose)
        sendPanel.addView(choose)
        sendPanel.addView(label("Receiver code (Android or desktop app)", 14))
        inviteInput = EditText(this).apply {
            hint = "Ask the other person to tap Receive and copy their code"
            setTextColor(white); setHintTextColor(muted); textSize = 14f
            minLines = 2; maxLines = 4; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setBackgroundColor(Color.rgb(20,21,25))
        }
        controls.add(inviteInput)
        sendPanel.addView(inviteInput)
        inviteNote = label("Paste a Pitlane Android or desktop Receive code. For iPhone, open Pitlane Web on both devices.", 13).apply { setTextColor(muted) }
        sendPanel.addView(inviteNote)
        inviteInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val value = s?.toString()?.trim().orEmpty()
                inviteNote.text = when {
                    value.isEmpty() -> "Paste a Pitlane Android or desktop Receive code. For iPhone, open Pitlane Web on both devices."
                    isNativeInvite(value) -> "Receiver code ready. Choose a file and tap Send."
                    value.startsWith("https://") || value.startsWith("http://") -> "This is a website link. Open Pitlane Web on both devices; it cannot be pasted into the app."
                    else -> "This is not a complete Pitlane Android or desktop Receive code."
                }
                inviteNote.setTextColor(if (value.isEmpty() || isNativeInvite(value)) muted else accent)
            }
        })
        sendPanel.addView(button("Scan receiver QR") { scanQr() })
        val send = button("Send file  ↗", true) { startSend() }
        controls.add(send); sendPanel.addView(send); root.addView(sendPanel)
        receivePanel = card()
        connectionSettings = column().apply { visibility = View.GONE }
        receivePanel.addView(button("Connection settings") {
            connectionSettings.visibility = if (connectionSettings.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        })
        connectionSettings.addView(label("Network interface", 14))
        addresses = Spinner(this)
        controls.add(addresses); connectionSettings.addView(addresses)
        connectionSettings.addView(label("Choose another connection if the devices cannot connect.", 13).apply { setTextColor(muted) })
        receivePanel.addView(connectionSettings)
        val receive = button("Create receive code  ↙", true) { startReceive() }
        controls.add(receive); receivePanel.addView(receive)
        invitationBox = column()
        invitationBox.addView(label("Share this invitation only with the sender.", 13))
        invitationText = label("", 12).apply { setTextIsSelectable(true); visibility = View.GONE }
        invitationQr = ImageView(this).apply { contentDescription = "One-time receive invitation QR" }
        invitationBox.addView(invitationQr, LinearLayout.LayoutParams(dp(260), dp(260)))
        invitationBox.addView(button("Show code (advanced)") {
            invitationText.visibility = if (invitationText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        })
        invitationBox.addView(invitationText)
        invitationBox.addView(button("Copy invitation") {
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("Pitlane invitation", invitation))
            Toast.makeText(this, "Invitation copied", Toast.LENGTH_SHORT).show()
        })
        invitationBox.visibility = View.GONE
        receivePanel.addView(invitationBox); root.addView(receivePanel)
        val telemetry = card()
        telemetry.addView(label("LIVE SPEED", 16, true))
        gauge = SpeedGauge(this)
        telemetry.addView(gauge, LinearLayout.LayoutParams(-1, dp(225)))
        peakLabel = label("Peak  0.0 MB/s", 14)
        bytesLabel = label("0 B / 0 B", 14)
        telemetry.addView(peakLabel); telemetry.addView(bytesLabel)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; progressTintList = android.content.res.ColorStateList.valueOf(accent) }
        telemetry.addView(progress, LinearLayout.LayoutParams(-1, dp(12)))
        root.addView(telemetry)
        status = label("Ready. Connect both devices to the same Wi-Fi or Ethernet.", 14)
        root.addView(status)
        cancel = button("Cancel transfer") { stopTransfer() }.apply { visibility = View.GONE }
        root.addView(cancel)
        save = button("Save received file…", true) {
            received?.let {
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream"
                    putExtra(Intent.EXTRA_TITLE, it.name)
                }, 2)
            }
        }.apply { visibility = View.GONE }
        root.addView(save)
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        val screen = FrameLayout(this)
        screen.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        scannerPanel = column().apply {
            contentDescription = "QR camera scanner"
            visibility = View.GONE
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setBackgroundColor(Color.rgb(16, 17, 20))
        }
        scannerPanel.addView(label("Scan receiver QR", 23, true))
        scannerHint = label("Scan the QR shown by Pitlane Android or desktop Receive.", 14)
        scannerPanel.addView(scannerHint)
        openWebRoom = button("Open this room in browser") {
            webRoomUrl?.let { url ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    stopScanner()
                } catch (_: Exception) {
                    scannerHint.text = "No browser could open the room. Copy this QR link into a browser instead."
                }
            }
        }.apply { visibility = View.GONE }
        scannerPanel.addView(openWebRoom)
        scannerView = QrScannerView(this,
            onCode = ::applyScannedCode,
            onError = { message ->
                if (scannerOpen) {
                    stopScanner()
                    status.text = "Camera could not open: $message Paste the receive code instead."
                    Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                }
            }
        )
        scannerPanel.addView(scannerView, LinearLayout.LayoutParams(-1, 0, 1f))
        scannerPanel.addView(button("Close scanner") { stopScanner() })
        screen.addView(scannerPanel, FrameLayout.LayoutParams(-1, -1))
        setContentView(screen)
        showMode(true)
        loadAddresses()
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            discoveryLock = wifi.createMulticastLock("pitlane-discovery").apply {
                setReferenceCounted(false); acquire()
            }
            discovery = PeerDiscovery()
        } catch (_: Exception) { nearbyNote.text = "Discovery unavailable. Pair by QR." }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun label(value: String, size: Int, bold: Boolean = false) = TextView(this).apply {
        text = value; setTextColor(white); textSize = size.toFloat()
        if (bold) typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        setPadding(0, dp(5), 0, dp(5))
    }
    private fun card() = column().apply {
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply { setColor(Color.rgb(24,26,30)); cornerRadius = dp(12).toFloat() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14); bottomMargin = dp(14) }
    }
    private fun button(value: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value; isAllCaps = false; setTextColor(white)
        backgroundTintList = android.content.res.ColorStateList.valueOf(if (primary) accent else Color.rgb(45,48,55))
        minHeight = dp(48); setOnClickListener { action() }
    }
    private fun showMode(send: Boolean) {
        sendPanel.visibility = if (send) View.VISIBLE else View.GONE
        receivePanel.visibility = if (send) View.GONE else View.VISIBLE
        sendTab.alpha = if (send) 1f else .5f
        receiveTab.alpha = if (send) .5f else 1f
        if (!send && !busy) loadAddresses()
    }
    private fun scanQr() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 4)
            return
        }
        scannerOpen = true
        scannerHint.text = "Scan the QR shown by Pitlane Android or desktop Receive."
        scannerHint.setTextColor(white)
        webRoomUrl = null
        openWebRoom.visibility = View.GONE
        scannerPanel.visibility = View.VISIBLE
        scannerView.start()
    }
    private fun isNativeInvite(code: String) = Regex("^dropbox-v1://[^\\s/]{1,96}/[0-9a-fA-F]{64}/[0-9a-fA-F]{64}$").matches(code)
    internal fun applyScannedCode(code: String) {
        if (isNativeInvite(code)) {
            stopScanner()
            inviteInput.setText(code)
            showMode(true)
            status.text = "Receiver code scanned. Choose a file and tap Send."
        } else {
            val room = Uri.parse(code)
            webRoomUrl = if (room.scheme == "https" && room.authority == "pitlane-share.vercel.app") code else null
            openWebRoom.visibility = if (webRoomUrl != null) View.VISIBLE else View.GONE
            scannerHint.text = if (code.startsWith("https://") || code.startsWith("http://"))
                "This is a website room QR. Both devices must use Pitlane Web; the app cannot join this room directly."
            else "This QR is not a Pitlane Android or desktop Receive code. Try the QR shown on the receiver."
            scannerHint.setTextColor(accent)
        }
    }
    private fun stopScanner() {
        if (!scannerOpen) return
        scannerOpen = false
        scannerView.stop()
        webRoomUrl = null
        openWebRoom.visibility = View.GONE
        scannerPanel.visibility = View.GONE
    }
    private fun loadAddresses() {
        val options = TransferEngine.connections()
        ips = options.map { it.first }
        addresses.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ips)
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = connectivity.activeNetwork?.let { connectivity.getLinkProperties(it) }
            ?.linkAddresses?.mapNotNull(LinkAddress::getAddress)?.mapNotNull { it.hostAddress }
            ?: emptyList()
        val selected = if (usbMode) options.indexOfFirst {
            Regex("^(usb|rndis|ncm|enx)").containsMatchIn(it.second) || it.first !in usbBaseline
        } else if (hotspot != null) options.indexOfFirst { it.first !in hotspotBaseline }
        else ips.indexOfFirst { it in active }
        if (selected >= 0) addresses.setSelection(selected)
        if (usbMode && selected < 0 && ips.isNotEmpty()) connectionNote.text = "USB connection not identified yet. Enable tethering, tap Refresh, or choose it in Connection settings."
    }

    private fun startHotspot() {
        if (hotspotStarting) return
        usbMode = false
        if (hotspot != null) {
            hotspot?.close(); hotspot = null
            hotspotButton.text = "No Wi-Fi? Start phone hotspot"
            connectionNote.text = "Phone hotspot stopped."
            loadAddresses()
            return
        }
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            val requested = if (Build.VERSION.SDK_INT >= 33) arrayOf(permission)
                else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            requestPermissions(requested, 3)
            return
        }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifi.isWifiEnabled) {
            connectionNote.text = "Turn on Wi-Fi, return here, then tap Start phone hotspot again."
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            return
        }
        connectionNote.text = "Starting a private hotspot…"
        hotspotBaseline = TransferEngine.connections().map { it.first }.toSet()
        hotspotStarting = true
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspotStarting = false
                    hotspot = reservation
                    val ssid: String?
                    val password: String?
                    if (Build.VERSION.SDK_INT >= 30) {
                        ssid = reservation.softApConfiguration.ssid
                        password = reservation.softApConfiguration.passphrase
                    } else {
                        @Suppress("DEPRECATION")
                        val legacy = reservation.wifiConfiguration
                        ssid = legacy?.SSID?.trim('"')
                        password = legacy?.preSharedKey?.trim('"')
                    }
                    hotspotButton.text = "Stop phone hotspot"
                    connectionNote.text = "On the laptop, join Wi-Fi ${ssid ?: "shown in Android Wi-Fi settings"} with password ${password ?: "shown in Android Wi-Fi settings"}. No internet needed. Then refresh and share the receive code."
                    loadAddresses()
                }
                override fun onStopped() {
                    hotspotStarting = false
                    hotspot = null; hotspotButton.text = "No Wi-Fi? Start phone hotspot"
                    connectionNote.text = "Hotspot stopped."
                    loadAddresses()
                }
                override fun onFailed(reason: Int) {
                    hotspotStarting = false
                    hotspot = null
                    connectionNote.text = "Could not start hotspot (code $reason). Check Wi-Fi and location settings, or use your phone's hotspot settings."
                }
            }, android.os.Handler(mainLooper))
        } catch (error: Exception) {
            hotspotStarting = false
            connectionNote.text = "Could not start hotspot: ${error.message ?: "Check Wi-Fi settings"}"
        }
    }

    private fun openUsbSettings() {
        usbMode = true
        usbBaseline = TransferEngine.connections().map { it.first }.toSet()
        connectionNote.text = "Connect the cable, turn on USB tethering in Android settings, then return and tap Refresh. The file travels over the cable."
        try { startActivity(Intent("android.settings.TETHER_SETTINGS")) }
        catch (_: Exception) { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startHotspot()
            else connectionNote.text = "Hotspot permission was declined. You can still use Wi-Fi or USB tethering."
        } else if (requestCode == 4) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) scanQr()
            else status.text = "Camera access was declined. Paste the receive code instead."
        }
    }

    override fun onResume() {
        super.onResume()
        if (::addresses.isInitialized && !busy) loadAddresses()
        if (scannerOpen && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            scannerView.start()
        }
    }
    override fun onPause() {
        if (scannerOpen) scannerView.stop()
        super.onPause()
    }
    private fun setBusy(value: Boolean) {
        busy = value
        controls.forEach { it.isEnabled = !value }
        save.isEnabled = !value
        cancel.visibility = if (value) View.VISIBLE else View.GONE
        if (value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun bytes(value: Long): String {
        val units = listOf(1e12 to "TB", 1e9 to "GB", 1e6 to "MB", 1e3 to "KB")
        for ((factor, unit) in units) if (value >= factor) return String.format(Locale.US, "%.1f %s", value / factor, unit)
        return "$value B"
    }
    private fun showQr(code: String) {
        val matrix: BitMatrix = MultiFormatWriter().encode(code, BarcodeFormat.QR_CODE, 512, 512)
        val bitmap = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
        }
        invitationQr.setImageBitmap(bitmap)
    }
    private fun begin(): Pair<Int, TransferEngine> {
        val id = ++generation
        peak = 0.0; previousTime = 0; lastSample = null; lastUpdate = 0
        gauge.speed = 0.0; peakLabel.text = "Peak  0.0 MB/s"; bytesLabel.text = "0 B / 0 B"; progress.progress = 0
        invitation = ""; invitationText.text = ""; invitationText.visibility = View.GONE; invitationBox.visibility = View.GONE; save.visibility = View.GONE
        setBusy(true)
        val transfer = TransferEngine(
            { phase -> runOnUiThread { if (id == generation) status.text = "$phase · Keep Pitlane open during the test." } },
            { count, total ->
                val now = SystemClock.elapsedRealtime()
                if (lastUpdate == 0L || now - lastUpdate >= 200 || count == total) {
                    val sampleTime = now
                    lastUpdate = now
                    runOnUiThread {
                        if (id == generation) {
                            if (lastSample != null && sampleTime > previousTime && count >= previousBytes) {
                                val speed = (count - previousBytes).toDouble() / (sampleTime - previousTime) / 1000
                                gauge.speed = speed; peak = maxOf(peak, speed)
                            }
                            lastSample = sampleTime; previousTime = sampleTime; previousBytes = count
                            peakLabel.text = String.format(Locale.US, "Peak  %.1f MB/s", peak)
                            bytesLabel.text = "${bytes(count)} / ${bytes(total)}"
                            progress.progress = if (total > 0) (count.toDouble() / total * 1000).toInt() else 0
                        }
                    }
                }
            }
        )
        engine = transfer
        return id to transfer
    }
    private fun complete(id: Int, message: String, file: File? = null) {
        runOnUiThread {
            if (id == generation) {
                setBusy(false); engine = null; gauge.speed = 0.0; status.text = message
                invitation = ""; invitationText.text = ""; invitationBox.visibility = View.GONE
                if (file != null) { received = file; save.visibility = View.VISIBLE }
            }
        }
    }
    private fun startSend() {
        val code = inviteInput.text.toString().trim()
        if (!isNativeInvite(code)) {
            inviteNote.text = if (code.startsWith("https://") || code.startsWith("http://"))
                "Website links work in Pitlane Web on both devices. This app needs a native Receive code."
            else "Paste the complete Pitlane Android or desktop Receive code before sending."
            inviteNote.setTextColor(accent)
            inviteInput.requestFocus()
            return
        }
        val uri = selected ?: run {
            fileLabel.text = "Choose a file before sending."
            fileLabel.setTextColor(accent)
            return
        }
        val (id, transfer) = begin()
        worker.execute {
            var staging: File? = null
            try {
                staging = File.createTempFile("send-", "", cacheDir).apply { delete(); mkdir() }
                var name = "file.bin"
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) name = cursor.getString(0) ?: name
                }
                require(name.isNotEmpty() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')) { "Choose a file with a regular file name." }
                val source = File(staging, name)
                runOnUiThread { if (id == generation) status.text = "Preparing selected file…" }
                contentResolver.openInputStream(uri)!!.use { input -> source.outputStream().use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        check(id == generation) { "Transfer stopped" }
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                } }
                transfer.send(source, code)
                runOnUiThread { if (id == generation) { progress.progress = 1000; inviteInput.setText("") } }
                complete(id, "Delivered and verified · ${bytes(source.length())}")
            } catch (error: Exception) {
                complete(id, error.message ?: "Transfer could not complete. Try again.")
            } finally { staging?.deleteRecursively() }
        }
    }
    private fun startReceive() {
        if (ips.isEmpty()) loadAddresses()
        val address = addresses.selectedItem as? String
        if (address == null) { status.text = "Connect to Wi-Fi or Ethernet, then try again."; return }
        val (id, transfer) = begin()
        worker.execute {
            try {
                val file = transfer.receive(File(filesDir, "received"), address) { code ->
                    runOnUiThread { if (id == generation) {
                        invitation = code; invitationText.text = code; showQr(code); invitationBox.visibility = View.VISIBLE
                    } }
                }
                runOnUiThread { if (id == generation) progress.progress = 1000 }
                complete(id, "Received and verified · ${file.name}", file)
            } catch (error: Exception) { complete(id, error.message ?: "Could not receive the file.") }
        }
    }
    private fun stopTransfer() {
        generation++; engine?.cancel(); engine = null
        setBusy(false); gauge.speed = 0.0
        invitation = ""; invitationText.text = ""; invitationBox.visibility = View.GONE
        status.text = "Stopped. Received progress stays on this phone for a retry."
    }
    @Deprecated("Activity result API used without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        if (requestCode == 1 && !busy) {
            selected = uri
            var name = "Selected file"
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) name = cursor.getString(0) ?: name
            }
            fileLabel.text = name
            fileLabel.setTextColor(white)
        } else if (requestCode == 2) {
            val file = received ?: return
            val id = ++generation
            setBusy(true); status.text = "Saving file…"
            worker.execute {
                try {
                    contentResolver.openOutputStream(uri, "wt")!!.use { output -> file.inputStream().use { input ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            check(id == generation) { "Save stopped" }
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    } }
                    complete(id, "File saved to your chosen location.", file)
                } catch (error: Exception) { complete(id, "Could not save: ${error.message}", file) }
            }
        }
    }
    override fun onDestroy() {
        stopScanner()
        generation++; engine?.cancel(); worker.shutdownNow(); hotspot?.close(); hotspot = null; discovery?.close()
        discoveryLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
