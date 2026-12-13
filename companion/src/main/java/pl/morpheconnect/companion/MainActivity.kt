package pl.morpheconnect.companion

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private var bridge: BridgeClient? = null
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var playerStatus: TextView
    private lateinit var code: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var reveal: Button
    private var codeVisible = false
    private var shownStatus: PlayerHostService.Status? = null
    private var shownCodeVisible = false

    private val refresh = object : Runnable {
        override fun run() {
            showStatus()
            handler.postDelayed(this, 750)
        }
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
            setOnClickListener { stopService(Intent(this@MainActivity, PlayerHostService::class.java)) }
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
        listOf(pairingStatus, playerStatus, start, stop, reveal, code).forEach { content.addView(it) }
        setContentView(ScrollView(this).apply { addView(content) })

        if (paired) {
            bridge = BridgeClient(this)
            bridge?.probe { line ->
                android.util.Log.i("ConnectCompanion", line)
                runOnUiThread { pairingStatus.append("\n$line") }
            }
        }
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
        if (code.text.toString() != visibleCode.orEmpty()) code.text = visibleCode.orEmpty()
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
