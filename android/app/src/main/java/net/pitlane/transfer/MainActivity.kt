package net.pitlane.transfer

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.widget.*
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
    private lateinit var status: TextView
    private lateinit var peakLabel: TextView
    private lateinit var bytesLabel: TextView
    private lateinit var invitationBox: LinearLayout
    private lateinit var invitationText: TextView
    private lateinit var addresses: Spinner
    private lateinit var connectionSettings: LinearLayout
    private lateinit var cancel: Button
    private lateinit var save: Button
    private lateinit var progress: ProgressBar
    private lateinit var gauge: SpeedGauge
    private val controls = mutableListOf<View>()
    private var ips = emptyList<String>()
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
        sendPanel.addView(label("Paste receiver's code", 14))
        inviteInput = EditText(this).apply {
            hint = "Ask the other person to tap Receive and copy their code"
            setTextColor(white); setHintTextColor(muted); textSize = 14f
            minLines = 2; maxLines = 4; inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setBackgroundColor(Color.rgb(20,21,25))
        }
        controls.add(inviteInput)
        sendPanel.addView(inviteInput)
        val send = button("Send file  ↗", true) { startSend() }
        controls.add(send); sendPanel.addView(send); root.addView(sendPanel)
        receivePanel = card()
        receivePanel.addView(label("Connect both devices to the same Wi-Fi, then share your code.", 14).apply { setTextColor(muted) })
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
        invitationText = label("", 12).apply { setTextIsSelectable(true) }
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
        setContentView(scroll)
        showMode(true)
        loadAddresses()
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
    private fun loadAddresses() {
        ips = TransferEngine.addresses()
        addresses.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ips)
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = connectivity.activeNetwork?.let { connectivity.getLinkProperties(it) }
            ?.linkAddresses?.mapNotNull(LinkAddress::getAddress)?.mapNotNull { it.hostAddress }
            ?: emptyList()
        val selected = ips.indexOfFirst { it in active }
        if (selected >= 0) addresses.setSelection(selected)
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
    private fun begin(): Pair<Int, TransferEngine> {
        val id = ++generation
        peak = 0.0; previousTime = 0; lastSample = null; lastUpdate = 0
        gauge.speed = 0.0; peakLabel.text = "Peak  0.0 MB/s"; bytesLabel.text = "0 B / 0 B"; progress.progress = 0
        invitation = ""; invitationText.text = ""; invitationBox.visibility = View.GONE; save.visibility = View.GONE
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
        val uri = selected ?: return Toast.makeText(this, "Choose a file first", Toast.LENGTH_SHORT).show()
        val code = inviteInput.text.toString().trim()
        if (!code.startsWith("dropbox-v1://")) { status.text = "Paste a complete receiver invitation."; return }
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
                        invitation = code; invitationText.text = code; invitationBox.visibility = View.VISIBLE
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
        generation++; engine?.cancel(); worker.shutdownNow()
        super.onDestroy()
    }
}
