package pl.morpheconnect.companion

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors

/** MCC Graphite + Amber: real playback state, not a second playback engine. */
class DashboardActivity : ComponentActivity() {
    private val bg = 0xff0e0f12.toInt()
    private val panel = 0xff1c1d21.toInt()
    private val edge = 0xff34353a.toInt()
    private val amber = 0xfff6b04c.toInt()
    private val ink = 0xfff2efea.toInt()
    private val muted = 0xffa6a4a1.toInt()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val artworkWorker = Executors.newSingleThreadExecutor()
    private val remote by lazy { RemotePlayer.shared(this) }
    private var local: LocalPlayer? = null
    private var running = false
    private var busy = false
    private var commandPending = false
    private var state = JSONObject()
    private var artKey = "-"
    private lateinit var device: TextView
    private lateinit var connection: TextView
    private lateinit var artwork: ImageView
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var progress: SeekBar
    private lateinit var times: TextView
    private lateinit var prev: Button
    private lateinit var play: Button
    private lateinit var next: Button
    private lateinit var volume: SeekBar
    private lateinit var volumeText: TextView
    private lateinit var queue: LinearLayout
    private lateinit var queueHeading: TextView
    private lateinit var error: TextView
    private var seeking = false
    private var adjusting = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density + .5f).toInt()
    private fun shape(color: Int, radius: Int = 16, stroke: Int = edge) =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun label(value: String, size: Float, color: Int = ink, bold: Boolean = false) =
        TextView(this).apply { text = value; textSize = size; setTextColor(color); if (bold) setTypeface(null, Typeface.BOLD) }
    private fun add(parent: LinearLayout, view: View, top: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }
    private fun card() = column().apply { background = shape(panel); setPadding(dp(16),dp(14),dp(16),dp(14)) }
    private fun button(value: String, filled: Boolean = false, action: () -> Unit) =
        Button(this).apply {
            text = value; isAllCaps = false; textSize = 14f
            setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()), intArrayOf(muted, if(filled) bg else amber)))
            background = shape(if(filled) amber else 0xff25262b.toInt(), 14)
            minHeight = dp(48); minimumHeight = dp(48)
            setPadding(dp(8),dp(6),dp(8),dp(6)); setOnClickListener { action() }
        }
    private fun weighted(parent: LinearLayout, view: View) {
        parent.addView(view, LinearLayout.LayoutParams(0,-2,1f).apply { marginEnd = dp(4); marginStart = dp(4) })
    }
    private fun seek() = SeekBar(this).apply {
        progressTintList = ColorStateList.valueOf(amber); thumbTintList = ColorStateList.valueOf(amber)
        progressBackgroundTintList = ColorStateList.valueOf(edge); max = 1000
    }
    private fun req(op: String) = JSONObject().put("op",op)
    private fun selected() = getSharedPreferences("lan_client",MODE_PRIVATE).getString("selected","").orEmpty()
    private fun current(s: JSONObject): JSONObject? {
        val rows = s.optJSONArray("items") ?: return null
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.firstOrNull { it.optBoolean("current") }
    }
    private fun openMusic() {
        val launch = packageManager.getLaunchIntentForPackage(MORPHE_PACKAGE)
        if (launch != null) startActivity(launch) else Toast.makeText(this,"Nie znaleziono MYM",Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg; window.navigationBarColor = bg
        window.decorView.systemUiVisibility = 0
        val root = column().apply { setBackgroundColor(bg); setPadding(dp(16),dp(12),dp(16),dp(24)) }
        val header = row()
        header.addView(label("MCC",28f,amber,true), LinearLayout.LayoutParams(0,-2,1f))
        header.addView(button("Ustawienia") { startActivity(Intent(this, MainActivity::class.java)) })
        add(root,header)
        add(root,label("MORPHE CONNECT  /  AUDIO",11f,muted,true),2)

        val target = card()
        val targetRow = row()
        val info = column()
        device = label("Odtwarzacz",20f,ink,true); connection = label("Sprawdzanie połączenia…",13f,muted)
        add(info,device); add(info,connection,4)
        targetRow.addView(info,LinearLayout.LayoutParams(0,-2,1f))
        targetRow.addView(button("Urządzenia") { devices() })
        add(target,targetRow); add(root,target,16)

        val now = card().apply { background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(0xff352a20.toInt(),panel,bg)).apply { cornerRadius=dp(18).toFloat(); setStroke(dp(1),edge) } }
        add(now,label("TERAZ ODTWARZANE",11f,amber,true))
        val media = row()
        artwork = ImageView(this).apply { background=shape(bg,12); scaleType=ImageView.ScaleType.CENTER_CROP; clipToOutline=true; contentDescription="Okładka utworu" }
        media.addView(artwork,LinearLayout.LayoutParams(dp(96),dp(96)).apply { marginEnd=dp(14) })
        val metadata = column()
        title=label("Brak utworu",21f,ink,true).apply { maxLines=3 }
        artist=label("",15f,muted).apply { maxLines=2 }
        add(metadata,title); add(metadata,artist,5)
        media.addView(metadata,LinearLayout.LayoutParams(0,-2,1f))
        add(now,media,16)
        progress=seek()
        progress.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar:SeekBar) { seeking=true }
            override fun onProgressChanged(bar:SeekBar,value:Int,fromUser:Boolean) {}
            override fun onStopTrackingTouch(bar:SeekBar) {
                seeking=false
                val duration=state.optJSONObject("clock")?.optLong("duration") ?: 0L
                if(duration>0) transport("SEEK",duration*bar.progress/1000)
            }
        })
        add(now,progress,12); times=label("—",12f,muted); add(now,times)
        val controls=row()
        prev=button("◀◀") { transport("SKIP_PREVIOUS") }.apply { contentDescription="Poprzedni utwór" }
        play=button("▶",true) { transport(if(isPlaying()) "PAUSE" else "PLAY") }.apply { contentDescription="Odtwórz lub wstrzymaj" }
        next=button("▶▶") { transport("SKIP_NEXT") }.apply { contentDescription="Następny utwór" }
        weighted(controls,prev); weighted(controls,play); weighted(controls,next); add(now,controls,12)
        add(root,now,12)

        val volCard=card()
        volumeText=label("GŁOŚNOŚĆ  —",13f,amber,true); add(volCard,volumeText)
        volume=seek()
        volume.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar:SeekBar) { adjusting=true }
            override fun onProgressChanged(bar:SeekBar,value:Int,fromUser:Boolean) {}
            override fun onStopTrackingTouch(bar:SeekBar) {
                adjusting=false
                val min=state.optJSONObject("hostVolume")?.optInt("minimum") ?: 0
                val id=selected()
                command { remote.call(req("VOLUME_SET").put("player",id).put("volume",min+bar.progress)) }
            }
        })
        add(volCard,volume,4); add(root,volCard,12)
        val shortcuts=row()
        weighted(shortcuts,button("Transfer / MYM") { openMusic() })
        weighted(shortcuts,button("Radio RELAX") { radio() })
        add(root,shortcuts,12)
        val qCard=card()
        queueHeading=label("NASTĘPNE UTWORY",12f,amber,true); add(qCard,queueHeading)
        queue=column(); add(qCard,queue,8); add(root,qCard,12)
        error=label("",13f,muted); add(root,error,8)
        setContentView(ScrollView(this).apply { setBackgroundColor(bg); isFillViewport=true; addView(root) })
        render(JSONObject())
    }

    private fun snapshot(): JSONObject {
        val id=selected()
        if(id.isNotEmpty()) return remote.call(req("VIEW"))
        val base=remote.call(req("VIEW"))
        if(base.optJSONObject("radio")?.optBoolean("active")!=true) {
            val music=runCatching { local?.call(req("SNAPSHOT")) }.getOrNull()
            if(music?.optBoolean("ok")==true) {
                for(key in listOf("clock","items")) if(music.has(key)) base.put(key,music.get(key))
            }
        }
        return base
    }
    private fun isPlaying(): Boolean {
        val radio=state.optJSONObject("radio")
        return if(radio?.optBoolean("active")==true) radio.optBoolean("playing") else state.optJSONObject("clock")?.optBoolean("playing")==true
    }
    private fun command(action:()->JSONObject) {
        if(commandPending || !running) return
        commandPending=true
        worker.execute {
            val result=runCatching { action() }
            val fresh=runCatching { snapshot() }.getOrNull()
            main.post {
                commandPending=false
                if(!running) return@post
                fresh?.let { render(it) }
                error.text=result.exceptionOrNull()?.message ?: result.getOrNull()?.let { if(it.optBoolean("ok")) "" else it.optString("error","Operacja niedostępna") }.orEmpty()
            }
        }
    }
    private val poll=object:Runnable {
        override fun run() {
            if(!running) return
            if(!busy && !commandPending) {
                busy=true
                worker.execute {
                    val fresh=runCatching { snapshot() }
                    main.post {
                        busy=false
                        if(running) {
                            fresh.getOrNull()?.let { render(it) } ?: run { render(JSONObject()); error.text="Nie udało się odczytać stanu odtwarzacza." }
                        }
                    }
                }
            }
            main.postDelayed(this,1500)
        }
    }
    private fun transport(action:String,position:Long=0) {
        val id=selected()
        val radio=state.optJSONObject("radio")
        val item=current(state)
        command {
            check(selected()==id) { "Odtwarzacz został zmieniony." }
            if(id.isNotEmpty()) remote.call(req("SYSTEM_TRANSPORT").put("player",id).put("action",action).put("position",position))
            else if(radio?.optBoolean("active")==true) {
                if(action=="PLAY") remote.call(req("RADIO_PLAY").put("station",radio.getString("station")))
                else if(action=="PAUSE") remote.call(req("RADIO_PAUSE"))
                else playerError("Niedostępne podczas radia.")
            } else {
                val player=checkNotNull(local) { "Otwórz MYM i sparuj MCC." }
                val fresh=player.call(req("SNAPSHOT"))
                val live=checkNotNull(current(fresh)) { "Brak bieżącego utworu." }
                check(live.optString("id")==item?.optString("id")) { "Utwór został zmieniony." }
                val cmd=req(if(action=="PLAY" || action=="PAUSE") "PLAY" else action).put("id",UUID.randomUUID().toString())
                if(action=="PLAY" || action=="PAUSE") cmd.put("item",live.getString("id")).put("videoId",live.getString("videoId")).put("playing",action=="PLAY")
                if(action=="SEEK") cmd.put("videoId",live.getString("videoId")).put("position",position)
                player.call(cmd)
            }
        }
    }
    private fun fmt(ms:Long):String = if(ms<0) "—" else String.format(java.util.Locale.ROOT,"%d:%02d",ms/60000,(ms/1000)%60)
    private fun render(s:JSONObject) {
        state=s
        val id=selected()
        val ok=s.optBoolean("ok") && (id.isEmpty() || s.optString("connection")=="connected")
        device.text=s.optString("deviceName",if(id.isEmpty()) deviceName(this) else "Odtwarzacz Wi-Fi")
        connection.text=if(!ok) "●  Brak połączenia" else if(id.isEmpty()) "●  Odtwarzanie lokalne" else "●  Połączono przez Wi-Fi"
        connection.setTextColor(if(ok) 0xff91c7a2.toInt() else muted)
        val r=s.optJSONObject("radio")
        val radio=r?.optBoolean("active")==true
        val item=current(s)
        val clock=s.optJSONObject("clock")
        title.text=if(!ok) "Odtwarzacz niedostępny" else if(radio) r?.optString("streamTitle").orEmpty().ifBlank { r?.optString("name").orEmpty().ifBlank { "Radio" } } else item?.optString("title").orEmpty().ifBlank { "Brak utworu" }
        artist.text=if(radio) r?.optString("name").orEmpty() else item?.optString("artist").orEmpty()
        val ready=ok && (radio || (item!=null && clock?.has("playing")==true))
        val actions=clock?.optLong("actions") ?: 0L
        play.text=if(isPlaying()) "Ⅱ" else "▶"; play.isEnabled=ready
        prev.isEnabled=ready && !radio && (actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS)!=0L
        next.isEnabled=ready && !radio && (actions and PlaybackState.ACTION_SKIP_TO_NEXT)!=0L
        val dur=clock?.optLong("duration") ?: 0L
        val pos=clock?.optLong("position",-1) ?: -1L
        progress.isEnabled=ready && !radio && dur>0 && (actions and PlaybackState.ACTION_SEEK_TO)!=0L
        if(!seeking) progress.progress=if(dur>0 && !radio) (pos.coerceIn(0,dur)*1000/dur).toInt() else 0
        times.text=if(radio) "NA ŻYWO" else fmt(pos)+"   /   "+fmt(if(dur>0) dur else -1)
        val v=s.optJSONObject("hostVolume")
        volume.isEnabled=ok && v!=null
        if(v!=null && !adjusting) {
            val min=v.optInt("minimum"); val max=v.optInt("maximum",15); val limit=v.optInt("limit",max)
            volume.max=(limit-min).coerceAtLeast(0); volume.progress=(v.optInt("volume")-min).coerceIn(0,volume.max)
            val pct=if(max>min) ((v.optInt("volume")-min)*100/(max-min)).coerceIn(0,100) else 0
            volumeText.text="GŁOŚNOŚĆ  "+pct+"%"+if(limit<max) "  ·  LIMIT "+v.optInt("limitPercent",100)+"%" else ""
        } else if(v==null) volumeText.text="GŁOŚNOŚĆ  —"
        val rows=s.optJSONArray("items")
        val upcoming=if(rows==null || !ok || radio) emptyList() else (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.dropWhile { !it.optBoolean("current") }.drop(1)
        val sig=upcoming.take(5).joinToString("|") { it.optString("id")+it.optString("title")+it.optString("artist") }
        if(queue.tag!=sig) {
            queue.tag=sig; queue.removeAllViews()
            if(upcoming.isEmpty()) add(queue,label("Brak dostępnej kolejki",13f,muted))
            upcoming.take(5).forEachIndexed { index, entry ->
                add(queue,label((index+1).toString().padStart(2,'0')+"   "+entry.optString("title"),15f,ink,true),10)
                add(queue,label("       "+entry.optString("artist"),12f,muted),2)
            }
        }
        queueHeading.text="NASTĘPNE UTWORY"+if(upcoming.isNotEmpty()) "  ·  "+upcoming.size else ""
        loadArt(if(ok && !radio) item?.optString("videoId").orEmpty() else "")
    }
    private fun loadArt(key:String) {
        if(key==artKey) return
        artKey=key; artwork.setImageResource(android.R.drawable.ic_media_play)
        if(!key.matches(Regex("[A-Za-z0-9_-]{11}"))) return
        artworkWorker.execute {
            val bitmap=runCatching {
                val c=java.net.URL("https://i.ytimg.com/vi/"+key+"/mqdefault.jpg").openConnection() as java.net.HttpURLConnection
                try { c.connectTimeout=4000; c.readTimeout=4000; c.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) } } finally { c.disconnect() }
            }.getOrNull()
            main.post { if(running && artKey==key && bitmap!=null) artwork.setImageBitmap(bitmap) }
        }
    }
    private fun devices() {
        if(commandPending) return
        commandPending=true
        worker.execute {
            val list=runCatching { remote.call(req("LAN_LIST")) }
            main.post {
                commandPending=false
                if(!running) return@post
                val rows=list.getOrNull()?.optJSONArray("players")
                val labels=mutableListOf("Ten telefon")
                val ids=mutableListOf("")
                if(rows!=null) for(i in 0 until rows.length()) {
                    val r=rows.optJSONObject(i) ?: continue
                    if(r.optBoolean("paired") && !r.optBoolean("unavailable")) { labels.add(r.optString("name")); ids.add(r.optString("id")) }
                }
                val active=selected()
                val display=labels.mapIndexed { i,name -> if(ids[i]==active) "●  "+name else "○  "+name }
                android.app.AlertDialog.Builder(this).setTitle("Urządzenia • wybór w MYM")
                    .setItems(display.toTypedArray()) { _, i -> if(ids[i]!=active) openMusic() }
                    .setNeutralButton("Parowanie") { _,_ -> startActivity(Intent(this,MainActivity::class.java)) }
                    .setNegativeButton("Zamknij",null).show()
            }
        }
    }
    private fun radio() {
        val stations=RadioEngine.stationCatalog()
        val choices=(0 until stations.length()).mapNotNull { stations.optJSONObject(it) }.filter { it.optString("category")=="RELAX" }
        android.app.AlertDialog.Builder(this).setTitle("Radio RELAX")
            .setItems(choices.map { it.optString("name") }.toTypedArray()) { _, i ->
                val id=selected()
                command { check(id==selected()); remote.call(req("RADIO_PLAY").put("station",choices[i].getString("id"))) }
            }.setNegativeButton("Anuluj",null).show()
    }
    override fun onStart() {
        super.onStart(); running=true
        if(pairingCapability(this)!=null) local=LocalPlayer(this).also { runCatching { it.bind() } }
        main.post(poll)
    }
    override fun onStop() {
        running=false; main.removeCallbacks(poll)
        local?.let { runCatching { it.close() } }; local=null
        super.onStop()
    }
    override fun onDestroy() { worker.shutdownNow(); artworkWorker.shutdownNow(); super.onDestroy() }
}
