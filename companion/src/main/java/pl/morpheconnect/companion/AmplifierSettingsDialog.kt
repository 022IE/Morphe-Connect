package pl.morpheconnect.companion

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

internal fun showAmplifierSettings(activity: Activity) {
    val existing = runCatching { TuyaAmplifierSettings.read(activity) }.getOrNull()
    val prefs = TuyaAmplifierSettings.prefs(activity)
    val panel = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val p = (20 * resources.displayMetrics.density).toInt()
        setPadding(p, p, p, p)
    }
    fun label(value: String) = TextView(activity).apply { text = value }.also { panel.addView(it) }
    fun field(title: String, value: String, password: Boolean = false): EditText {
        label(title)
        return EditText(activity).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or (if (password)
                InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            setText(value)
        }.also { panel.addView(it) }
    }

    val enabled = Switch(activity).apply {
        text = "Automatyczne zasilanie wzmacniacza"
        isChecked = existing != null && prefs.getBoolean("enabled", false)
    }
    panel.addView(enabled)
    label("Tylko w trybie gospodarza MCC. Multimedia odtwarzane w Androidzie włączają urządzenie Tuya; 15 minut bez aktywnego audio je wyłącza. Bez mikrofonu.")
    label("Region projektu Tuya Cloud")
    val names = TuyaAmplifierConfig.ENDPOINTS.keys.toList()
    val region = Spinner(activity).apply {
        adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, names)
        setSelection(names.indexOf(existing?.region.orEmpty()).coerceAtLeast(0))
    }
    panel.addView(region)
    val accessId = field("Access ID", existing?.accessId.orEmpty())
    val secret = field("Access Secret", existing?.secret.orEmpty(), true)
    val device = field("Device ID (gniazdo wzmacniacza)", existing?.deviceId.orEmpty())
    val switchCode = field("Kod przełącznika", existing?.switchCode ?: "switch_1")
    val result = label(AmplifierPower.status)

    fun config(): TuyaAmplifierConfig = TuyaAmplifierConfig(
        names[region.selectedItemPosition], accessId.text.toString().trim(), secret.text.toString().trim(),
        device.text.toString().trim(), switchCode.text.toString().trim()).also { it.validate() }

    val dialog = AlertDialog.Builder(activity).setTitle("Zasilanie wzmacniacza · Tuya")
        .setView(ScrollView(activity).apply { addView(panel) })
        .setNegativeButton("Anuluj", null)
        .setNeutralButton("Sprawdź połączenie", null)
        .setPositiveButton("Zapisz", null).create()
    dialog.setOnShowListener {
        val check = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        check.setOnClickListener {
            val current = try { config() } catch (e: IllegalArgumentException) {
                result.text = e.message ?: "Sprawdź konfigurację."
                return@setOnClickListener
            }
            check.isEnabled = false
            result.text = "Sprawdzanie stanu w Tuya…"
            Thread({
                val message = try {
                    if (TuyaAmplifierClient(current).readPower())
                        "Połączenie działa. Przełącznik jest włączony."
                    else "Połączenie działa. Przełącznik jest wyłączony."
                } catch (e: TuyaApiException) {
                    "Tuya zwróciła błąd ${e.code}. Sprawdź projekt, region i uprawnienia."
                } catch (_: Exception) {
                    "Nie udało się odczytać stanu. Sprawdź połączenie i kod przełącznika."
                }
                activity.runOnUiThread {
                    if (dialog.isShowing && !activity.isDestroyed) {
                        result.text = message
                        check.isEnabled = true
                    }
                }
            }, "MCC Tuya check").start()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!enabled.isChecked) {
                // Always allow disabling, even if stored credentials cannot be decrypted.
                runCatching { TuyaAmplifierSettings.save(activity, config(), false) }
                    .onFailure { TuyaAmplifierSettings.disable(activity) }
                dialog.dismiss()
                return@setOnClickListener
            }
            val current = try { config() } catch (e: IllegalArgumentException) {
                result.text = e.message ?: "Sprawdź konfigurację."
                return@setOnClickListener
            }
            try {
                TuyaAmplifierSettings.save(activity, current, true)
                Toast.makeText(activity, "Zapisano automat Tuya na tym telefonie.", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } catch (_: Exception) {
                result.text = "Nie udało się bezpiecznie zapisać ustawień Tuya."
            }
        }
    }
    dialog.show()
}
