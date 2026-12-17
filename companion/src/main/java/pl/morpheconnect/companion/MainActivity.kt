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
    private var bridge: BridgeClient? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var playerStatus: TextView
    private lateinit var code: TextView
    private lateinit var qr: ImageView
    private lateinit var scanStatus: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var reveal: Button
    private var codeVisible = false
    private lateinit var smartButton: Button
    private val smartPermission = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        getSharedPreferences("smart_volume", MODE_PRIVATE).edit().putBoolean("enabled", granted).apply()
        updateSmartButton()
    }

    private fun updateSmartButton() {
        if (!::smartButton.isInitialized) return
        val enabled = getSharedPreferences("smart_volume", MODE_PRIVATE).getBoolean("enabled", false) &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        smartButton.text = if (enabled) "SmartVolume: włączony — wyłącz" else "SmartVolume: włącz wyrównywanie"
    }
    private var shownStatus: PlayerHostService.Status? = null
    private var shownCodeVisible = false

    private val refresh = object : Runnable {
        override fun run() {
            showStatus()
            handler.postDelayed(this, 750)
        }
    }

    private val scanPlayer = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        scanStatus.text = try {
            savePlayerCode(PlayerCode.parse(text))
            "Kod zapisany. W Morphe otwórz Sterowanie Jam → Odtwarzacz Wi-Fi i wybierz odtwarzacz."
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
            text = if (paired) "Sparowano z Morphe." else "Sparuj Companion w ustawieniach Jam w Morphe."
        }
        playerStatus = TextView(this)
        start = Button(this).apply {
            text = "Udostępnij ten odtwarzacz przez Wi-Fi"
            setOnClickListener {
                startForegroundService(Intent(this@MainActivity, PlayerHostService::class.java))
            }
        }
        stop = Button(this).apply {
            text = "Zatrzymaj udostępnianie"
            setOnClickListener {
                getSharedPreferences("host_config", MODE_PRIVATE).edit().putBoolean("share_requested", false).apply()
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
        val diagnostic = Button(this).apply {
            text = "Diagnostyka"
            setOnClickListener { showDiagnostics() }
        }
        listOf(pairingStatus, scan, scanStatus, playerStatus, start, stop, smartButton, autoStart, reveal, qr, code, diagnostic)
            .forEach { content.addView(it) }
        setContentView(ScrollView(this).apply { addView(content) })

        if (paired && intent.component?.className == "pl.morpheconnect.companion.BridgeTest") {
            bridge = BridgeClient(this)
            bridge?.probe { line ->
                android.util.Log.i("ConnectCompanion", line)
                runOnUiThread { pairingStatus.append("\n$line") }
            }
        }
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
                appendLine("Rola: " + if (selected) "sterownik Wi-Fi" else if (host.active) "host" else "lokalnie")
                appendLine("Połączenie: " + if (selected) connection.getString("state", "connecting") else host.message)
                val latency = connection.getLong("latency", -1)
                appendLine("Opóźnienie: " + if (selected && latency >= 0) "$latency ms" else "—")
                appendLine("Źródło: " + if (selected) connection.getString("source", "—") else source.getString("source", "music"))
                appendLine("Ostatnia stacja: " + source.getString("station", "—"))
                appendLine("SmartVolume: " + if (selected) connection.getString("smart", "—") else PlayerHostService.localDiagnostics())
                appendLine("Ostatni błąd połączenia: " + connection.getString("error", ""))
            }
        }
        android.app.AlertDialog.Builder(this).setTitle("Diagnostyka MCC")
            .setView(ScrollView(this).apply { addView(info) })
            .setPositiveButton("Zamknij", null).show()
    }

    private fun showStatus() {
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
