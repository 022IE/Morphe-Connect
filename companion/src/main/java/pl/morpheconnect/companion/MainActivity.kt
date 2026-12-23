package pl.morpheconnect.companion

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    private val hostRole get() = DeviceRole.isHost
    private var bridge: BridgeClient? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var playerStatus: TextView
    private lateinit var code: TextView
    private lateinit var qr: ImageView
    private lateinit var scanStatus: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var reveal: Button
    private lateinit var amplifierStatus: TextView
    private var codeVisible = false
    private lateinit var smartButton: Button
    private val smartPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        getSharedPreferences("smart_volume", MODE_PRIVATE).edit().putBoolean("enabled", granted).apply()
        updateSmartButton()
    }

    private fun updateSmartButton() {
        if (!hostRole || !::smartButton.isInitialized) return
        val enabled = getSharedPreferences("smart_volume", MODE_PRIVATE).getBoolean("enabled", false) &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        smartButton.text = if (enabled) "SmartVolume: włączony — wyłącz" else "SmartVolume: włącz wyrównywanie"
    }
    private var shownStatus: PlayerHostService.Status? = null
    private var shownCodeVisible = false

    private val refresh = object : Runnable {
        override fun run() {
            if (hostRole) {
                showStatus()
                amplifierStatus.text = AmplifierPower.status
            }
            handler.postDelayed(this, 750)
        }
    }

    private val scanPlayer = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        scanStatus.text = try {
            savePlayerCode(PlayerCode.parse(text))
            "Kod zapisany. Wybierz odtwarzacz w menu Urządzenia pilota MCC."
        } catch (_: IllegalArgumentException) {
            "To nie jest kod Morphe Connect. Zeskanuj QR wyświetlony przez odtwarzacz."
        } catch (_: IllegalStateException) {
            "Nie udało się zapisać kodu. Zeskanuj go ponownie."
        }
        scanStatus.visibility = View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cap = intent.getStringExtra("cap")
        val valid = intent.action == "app.morphe.jam.PAIR" &&
            callingPackage == MORPHE_PACKAGE && cap != null && cap.matches(Regex("[0-9a-f]{64}"))
        if (valid) {
            getSharedPreferences("pair", MODE_PRIVATE).edit().putString("cap", cap).apply()
            setResult(RESULT_OK)
        }
        val paired = pairingCapability(this) != null
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val pairingStatus = TextView(this).apply {
            text = "Rola: ${DeviceRole.label}\n" + if (paired) "Sparowano z Morphe." else "Sparuj Companion w ustawieniach Jam w Morphe."
        }
        playerStatus = TextView(this)
        start = Button(this).apply {
            text = "Udostępnij ten odtwarzacz przez Wi-Fi"
            setOnClickListener {
                if (!hostRole) return@setOnClickListener
                startForegroundService(Intent(this@MainActivity, PlayerHostService::class.java))
            }
        }
        stop = Button(this).apply {
            text = "Zatrzymaj udostępnianie"
            setOnClickListener {
                getSharedPreferences("host_config", MODE_PRIVATE).edit().putBoolean("share_requested", false).apply()
                PlaybackRecovery.disarm(this@MainActivity)
                SleepPolicy(this@MainActivity).clear()
                stopService(Intent(this@MainActivity, PlayerHostService::class.java))
            }
        }
        reveal = Button(this).apply {
            text = "Pokaż kod parowania Wi-Fi"
            setOnClickListener {
                codeVisible = !codeVisible
                showStatus()
            }
        }
        code = TextView(this).apply {
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        qr = ImageView(this).apply {
            contentDescription = "Kod QR parowania odtwarzacza Wi-Fi"
            adjustViewBounds = true
            visibility = View.GONE
        }
        val scan = Button(this).apply {
            text = "Zeskanuj kod QR odtwarzacza"
            setOnClickListener {
                scanPlayer.launch(ScanOptions().apply {
                    setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    setPrompt("Zeskanuj kod QR z Companiona na odtwarzaczu")
                    setBeepEnabled(false)
                })
            }
        }
        scanStatus = TextView(this).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        smartButton = Button(this).apply {
            setOnClickListener {
                val prefs = getSharedPreferences("smart_volume", MODE_PRIVATE)
                if (prefs.getBoolean("enabled", false) &&
                    checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    prefs.edit().putBoolean("enabled", false).apply()
                    updateSmartButton()
                } else android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("SmartVolume na odtwarzaczu")
                    .setMessage("Pomiar RMS i poziomu szczytowego odtwarzanego sygnału. Android wymaga uprawnienia do nagrywania dźwięku; aplikacja nie używa mikrofonu i nie zapisuje nagrań. Włącz tylko na urządzeniu odtwarzającym.")
                    .setNegativeButton("Anuluj", null)
                    .setPositiveButton("Włącz") { _, _ ->
                        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                            prefs.edit().putBoolean("enabled", true).apply()
                            updateSmartButton()
                        } else smartPermission.launch(android.Manifest.permission.RECORD_AUDIO)
                    }.show()
            }
        }
        updateSmartButton()
        val autoStart = android.widget.Switch(this).apply {
            text = "Uruchamiaj udostępnianie po restarcie"
            val prefs = getSharedPreferences("host_config", MODE_PRIVATE)
            isChecked = prefs.getBoolean("auto_start", false)
            setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("auto_start", checked).apply() }
        }
        val name = Button(this).apply {
            text = "Nazwa: " + deviceName(this@MainActivity)
            setOnClickListener {
                val input = android.widget.EditText(this@MainActivity).apply {
                    setSingleLine(true); setText(deviceName(this@MainActivity))
                    filters = arrayOf(android.text.InputFilter.LengthFilter(32))
                }
                android.app.AlertDialog.Builder(this@MainActivity).setTitle("Nazwa odtwarzacza")
                    .setView(input).setNegativeButton("Anuluj",null)
                    .setPositiveButton("Zapisz") { _,_ ->
                        val value = input.text.toString().trim()
                        if (value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 40 &&
                            value.none { it.isISOControl() || it == '[' || it == ']' }) {
                            getSharedPreferences("host_config",MODE_PRIVATE).edit().putString("device_name",value).apply()
                            text = "Nazwa: " + value
                        } else android.widget.Toast.makeText(this@MainActivity,"Nieprawidłowa lub zbyt długa nazwa",android.widget.Toast.LENGTH_LONG).show()
                    }.show()
            }
        }
        val schedule = Button(this).apply {
            text = "Harmonogram głośności"
            setOnClickListener { showVolumeSchedule() }
        }
        val diagnostic = Button(this).apply {
            text = "Diagnostyka"
            setOnClickListener { showDiagnostics() }
        }
        val fade=android.widget.Switch(this).apply {
            text="SmartFade — płynne przejścia"
            val prefs=getSharedPreferences("host_config",MODE_PRIVATE)
            isChecked=prefs.getBoolean("smart_fade",true)
            setOnCheckedChangeListener { _,checked -> prefs.edit().putBoolean("smart_fade",checked).apply() }
        }
        val recovery=android.widget.Switch(this).apply {
            text="SmartRecovery — odzyskiwanie odtwarzania"
            val prefs=getSharedPreferences("host_config",MODE_PRIVATE)
            isChecked=prefs.getBoolean("smart_recovery",false)
            setOnCheckedChangeListener { _,checked ->
                prefs.edit().putBoolean("smart_recovery",checked).commit()
                if(!checked)PlaybackRecovery.disarm(this@MainActivity)
            }
        }
        val amplifier = Button(this).apply {
            text = "Zasilanie wzmacniacza (Tuya)"
            setOnClickListener { showAmplifierSettings(this@MainActivity) }
        }
        amplifierStatus = TextView(this).apply { text = AmplifierPower.status }
        val roleViews = if (hostRole) listOf(pairingStatus, playerStatus, start, stop, smartButton, autoStart, fade, recovery, name, schedule, amplifier, amplifierStatus, reveal, qr, code, diagnostic)
            else listOf(pairingStatus, scan, scanStatus, diagnostic)
        roleViews.forEach { content.addView(it) }
        setContentView(ScrollView(this).apply { addView(content) })

        if (hostRole && paired && intent.component?.className == "pl.morpheconnect.companion.BridgeTest") {
            bridge = BridgeClient(this)
            bridge?.probe { line ->
                android.util.Log.i("ConnectCompanion", line)
                runOnUiThread { pairingStatus.append("\n$line") }
            }
        }
    }

    private fun showVolumeSchedule() {
        if (!hostRole) return
        val prefs = getSharedPreferences("host_config",MODE_PRIVATE)
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,16,32,16) }
        val toggle = android.widget.Switch(this).apply {
            text = "Włącz ograniczenia czasowe"
            isChecked = prefs.getBoolean("volume_schedule_enabled",false)
        }
        val help = TextView(this).apply { text = "Każdy przedział w osobnym wierszu: HH:mm-HH:mm=procent. Np. 22:00-06:00=25. Limit działa, gdy usługa MCC jest uruchomiona." }
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
            val rows = runCatching { org.json.JSONArray(prefs.getString("volume_schedule","[]")) }.getOrElse { org.json.JSONArray() }
            fun time(m: Int) = String.format(java.util.Locale.ROOT,"%02d:%02d",m/60,m%60)
            setText((0 until rows.length()).mapNotNull { i ->
                rows.optJSONArray(i)?.let { time(it.getInt(0))+"-"+time(it.getInt(1))+"="+it.getInt(2) }
            }.joinToString("\n").ifBlank { "22:00-06:00=25" })
        }
        panel.addView(toggle); panel.addView(help); panel.addView(input)
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Harmonogram głośności")
            .setView(panel).setNegativeButton("Anuluj",null).setPositiveButton("Zapisz",null).create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val rows = org.json.JSONArray()
                    val lines = input.text.toString().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                    require(lines.size <= 64)
                    val pattern = Regex("(\\d{2}):(\\d{2})\\s*-\\s*(\\d{2}):(\\d{2})\\s*=\\s*(\\d{1,3})%?")
                    for (line in lines) {
                        val m = requireNotNull(pattern.matchEntire(line))
                        val (h1,m1,h2,m2,p) = m.destructured
                        val a=h1.toInt();val b=m1.toInt();val d=h2.toInt();val e=m2.toInt();val cap=p.toInt()
                        require(a in 0..23 && d in 0..23 && b in 0..59 && e in 0..59 && cap in 0..100)
                        rows.put(org.json.JSONArray().put(a*60+b).put(d*60+e).put(cap))
                    }
                    prefs.edit().putBoolean("volume_schedule_enabled",toggle.isChecked).putString("volume_schedule",rows.toString()).apply()
                    if (toggle.isChecked && PlayerHostService.hostStatus.active) runCatching { VolumeLimit(this).enforce() }
                    dialog.dismiss()
                } catch (_: Exception) { input.error = "Sprawdź format i zakresy godzin/procentów (maks. 64 wiersze)." }
            }
        }
        dialog.show()
    }

    private fun showDiagnostics() {
        val connection = getSharedPreferences("connection_state", MODE_PRIVATE)
        val source = getSharedPreferences("last_source", MODE_PRIVATE)
        val host = PlayerHostService.hostStatus
        val mym = runCatching { packageManager.getPackageInfo(MORPHE_PACKAGE, 0).versionName }.getOrNull() ?: "brak"
        val mcc = packageManager.getPackageInfo(packageName, 0).versionName
        val selected = getSharedPreferences("lan_client", MODE_PRIVATE).contains("selected")
        val info = TextView(this).apply {
            setPadding(32, 24, 32, 24)
            text = buildString {
                appendLine("MCC: $mcc")
                appendLine("MYM: $mym")
                appendLine("Rola: " + DeviceRole.label)
                appendLine("Połączenie: " + if (hostRole) host.message else if (selected) connection.getString("state", "connecting") else "Nie wybrano Note 4")
                val latency = connection.getLong("latency", -1)
                appendLine("Opóźnienie: " + if (selected && latency >= 0) "$latency ms" else "—")
                appendLine("Protokół: " + connection.getString("protocol","—"))
                appendLine("Heartbeat: " + connection.getLong("heartbeatAge",-1) + " ms")
                if (hostRole) appendLine("Limit lokalny: " + VolumeLimit(this@MainActivity).percent() + "%")
                appendLine("Źródło: " + if (selected) connection.getString("source", "—") else source.getString("source", "music"))
                appendLine("Ostatnia stacja: " + source.getString("station", "—"))
                appendLine("SmartVolume: " + if (hostRole) PlayerHostService.localDiagnostics() else connection.getString("smart", "—"))
                if (hostRole) appendLine(AmplifierPower.status)
                appendLine("Ostatni błąd połączenia: " + connection.getString("error", ""))
            }
        }
        android.app.AlertDialog.Builder(this).setTitle("Diagnostyka MCC")
            .setView(ScrollView(this).apply { addView(info) })
            .setPositiveButton("Zamknij", null).show()
    }

    private fun showStatus() {
        if (!hostRole) return
        val state = PlayerHostService.hostStatus
        if (shownStatus == state && shownCodeVisible == codeVisible) return
        shownStatus = state
        shownCodeVisible = codeVisible
        playerStatus.text = state.message
        start.isEnabled = !state.active && pairingCapability(this) != null
        stop.isEnabled = state.active
        reveal.visibility = if (state.code != null) View.VISIBLE else View.GONE
        reveal.text = if (codeVisible) "Ukryj kod parowania Wi-Fi" else "Pokaż kod parowania Wi-Fi"
        val visibleCode = state.code?.takeIf { codeVisible }
        code.visibility = if (visibleCode != null) View.VISIBLE else View.GONE
        if (code.text.toString() == visibleCode.orEmpty()) return
        code.text = visibleCode.orEmpty()
        qr.visibility = code.visibility
        val size = (300 * resources.displayMetrics.density).toInt()
        qr.setImageBitmap(visibleCode?.let {
            BarcodeEncoder().encodeBitmap(it, BarcodeFormat.QR_CODE, size, size)
        })
    }

    override fun onStart() {
        super.onStart()
        handler.post(refresh)
    }

    override fun onStop() {
        handler.removeCallbacks(refresh)
        codeVisible = false
        showStatus()
        super.onStop()
    }

    override fun onDestroy() {
        bridge?.close()
        super.onDestroy()
    }
}
