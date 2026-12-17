package pl.morpheconnect.companion

import org.json.JSONObject

/** Transfer never edits or recreates a queue silently. Both lanes and the selected index must match. */
internal object TransferPlan {
    private fun lane(state: JSONObject, name: String): List<String>? {
        val rows = state.optJSONArray(name) ?: return null
        return (0 until rows.length()).map { i ->
            rows.getJSONObject(i).getString("videoId")
        }
    }
    private fun current(state: JSONObject): Int {
        val rows = state.optJSONArray("items") ?: return -1
        val current = (0 until rows.length()).filter { rows.getJSONObject(it).optBoolean("current") }
        return current.singleOrNull() ?: -1
    }
    fun capture(state: JSONObject): JSONObject {
        check(state.optBoolean("ok")) { "Nie można odczytać źródła." }
        val radio = state.optJSONObject("radio")
        if (radio != null && radio.optBoolean("active")) {
            val phase = radio.optString("phase")
            check(phase in setOf("playing","connecting","retrying","paused")) { "Radio nie jest gotowe." }
            return JSONObject().put("source","radio").put("station",radio.getString("station"))
                .put("playing",phase != "paused")
        }
        check(state.optBoolean("musicReady")) { "Brak natywnej kolejki muzyki." }
        val clock = checkNotNull(state.optJSONObject("clock"))
        val index = current(state)
        val items = checkNotNull(lane(state,"items"))
        val autoplay = checkNotNull(lane(state,"autoplay"))
        check(index in items.indices && items[index] == clock.optString("videoId"))
        check(clock.has("playing") && clock.has("active") && clock.has("position") && clock.optLong("duration") > 0)
        check(clock.optBoolean("active") == clock.optBoolean("playing")) { "Poczekaj na zakończenie buforowania." }
        // Avoid unbounded wire messages. No artwork, credentials or opaque native objects.
        check(items.size+autoplay.size <= 1000) { "Kolejka jest zbyt długa." }
        return JSONObject().put("source","music").put("items",org.json.JSONArray(items))
            .put("autoplay",org.json.JSONArray(autoplay)).put("index",index)
            .put("videoId",items[index]).put("position",clock.getLong("position"))
            .put("playing",clock.getBoolean("playing"))
    }
    fun matches(plan: JSONObject, state: JSONObject): Boolean {
        if (plan.optString("source") == "radio") {
            val r = state.optJSONObject("radio") ?: return false
            return r.optBoolean("active") && r.optString("station") == plan.optString("station")
        }
        if (!state.optBoolean("musicReady") || state.optJSONObject("radio")?.optBoolean("active")==true) return false
        return runCatching {
            val actual = capture(state)
            actual.optString("source") == "music" &&
                actual.getJSONArray("items").toString() == plan.getJSONArray("items").toString() &&
                actual.getJSONArray("autoplay").toString() == plan.getJSONArray("autoplay").toString() &&
                actual.getInt("index") == plan.getInt("index") &&
                actual.getString("videoId") == plan.getString("videoId")
        }.getOrDefault(false)
    }
    fun paused(state: JSONObject, plan: JSONObject): Boolean =
        if (plan.optString("source") == "radio") state.optJSONObject("radio")?.optString("phase") == "paused"
        else state.optJSONObject("clock")?.optBoolean("playing",true)==false &&
            state.optJSONObject("clock")?.optBoolean("active",true)==false
}
