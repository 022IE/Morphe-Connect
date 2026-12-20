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
    private lateinit var prev: ImageButton
    private lateinit var play: ImageButton
    private lateinit var next: ImageButton
    private lateinit var volume: SeekBar
    private lateinit var volumeText: TextView
    private lateinit var queue: LinearLayout
    private lateinit var queueHeading: TextView
    private lateinit var error: TextView
    private var seeking = false
    private var adjusting = false
    private var volumePending = false
    private var queuedVolume: Pair<String,Int>? = null
    private lateinit var rightTime: TextView
    private lateinit var volumeCard: LinearLayout
    private val thumbs = android.util.LruCache<String, android.graphics.Bitmap>(32)

    private fun dp(v: Int) = (v * resources.displayMetrics.density + .5f).toInt()
    private fun shape(color: Int, radius: Int = 13, stroke: Int = edge) =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }
    private fun surface(top:Int=0xff25262a.toInt(), bottom:Int=0xff17181b.toInt(), radius:Int=13, stroke:Int=edge) =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(top,bottom)).apply {
            cornerRadius=dp(radius).toFloat(); setStroke(dp(1),stroke)
        }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private fun label(value: String, size: Float, color: Int = ink, bold: Boolean = false) =
        TextView(this).apply {
            text = value; textSize = size; setTextColor(color); includeFontPadding=false
            typeface=Typeface.create(if(bold) "sans-serif-medium" else "sans-serif",Typeface.NORMAL)
        }
    private fun add(parent: LinearLayout, view: View, top: Int = 0) {
        parent.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    }
    private fun card() = column().apply { background = surface(); setPadding(dp(13),dp(12),dp(13),dp(12)) }
    private fun icon(name:String, color:Int=amber): android.graphics.drawable.Drawable = MccIcon(name,color)
    private fun glyph(name:String,color:Int=amber):ImageView = ImageView(this).apply { setImageDrawable(icon(name,color)); scaleType=ImageView.ScaleType.FIT_CENTER }
    private fun iconButton(name:String, description:String, size:Int=46, primary:Boolean=false, action:()->Unit) =
        ImageButton(this).apply {
            contentDescription=description
            setImageDrawable(icon(name,ink)); scaleType=ImageView.ScaleType.FIT_CENTER
            val pad=dp(if(primary) 17 else 12); setPadding(pad,pad,pad,pad)
            background=android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33f6b04c),if(primary)
                surface(0xff30271e.toInt(),0xff141517.toInt(),100,amber) else null,shape(Color.WHITE,100,0))
            layoutParams=LinearLayout.LayoutParams(dp(size),dp(size))
            setOnClickListener { action() }
        }
    private fun tile(name:String, caption:String, action:()->Unit):LinearLayout = column().apply {
        gravity=Gravity.CENTER; background=android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x22f6b04c),surface(),null)
        val i=glyph(name); addView(i,LinearLayout.LayoutParams(dp(23),dp(23)))
        addView(label(caption,11f,ink),LinearLayout.LayoutParams(-2,-2).apply{topMargin=dp(7)})
        minimumHeight=dp(68); setPadding(dp(3),dp(9),dp(3),dp(9)); isClickable=true; isFocusable=true
        contentDescription=caption; setOnClickListener{action()}
    }
    private fun weighted(parent: LinearLayout, view: View) {
        parent.addView(view, LinearLayout.LayoutParams(0,-2,1f).apply { marginEnd = dp(3); marginStart = dp(3) })
    }
    private fun seek() = SeekBar(this).apply {
        val track=android.graphics.drawable.LayerDrawable(arrayOf(shape(0xff4a4540.toInt(),4,0),
            android.graphics.drawable.ClipDrawable(shape(amber,4,0),Gravity.LEFT,android.graphics.drawable.ClipDrawable.HORIZONTAL)))
        track.setId(0,android.R.id.background); track.setId(1,android.R.id.progress)
        for(i in 0..1){track.setLayerHeight(i,dp(4));track.setLayerGravity(i,Gravity.FILL_HORIZONTAL or Gravity.CENTER_VERTICAL)}
        progressDrawable=track
        val knob=GradientDrawable().apply { shape=GradientDrawable.OVAL; setColor(amber); setStroke(dp(1),0xffffd99c.toInt()); setSize(dp(12),dp(12)) }
        thumb=knob; thumbOffset=dp(6); max=1000
        setPadding(dp(1),0,dp(1),0); minimumHeight=dp(32)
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
        val root = column().apply { setBackgroundColor(bg); setPadding(dp(14),dp(4),dp(14),dp(16)) }
        val header = row()
        header.addView(iconButton("menu","Ustawienia",44){startActivity(Intent(this,MainActivity::class.java))})
        val brand=row().apply { gravity=Gravity.CENTER }
        brand.addView(glyph("wave"),LinearLayout.LayoutParams(dp(26),dp(26)).apply{marginEnd=dp(6)})
        brand.addView(label("MCC",23f,ink,true))
        header.addView(brand,LinearLayout.LayoutParams(0,dp(46),1f))
        header.addView(iconButton("search","Szukaj w MYM",44){openMusic()})
        add(root,header)
        val target = card()
        val targetRow = row()
        targetRow.addView(glyph("device"),LinearLayout.LayoutParams(dp(39),dp(32)).apply{marginEnd=dp(12)})
        val info = column()
        device = label("Odtwarzacz",17f,ink,true).apply{maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END}
        connection = label("Sprawdzanie...",12f,muted).apply{maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END}
        add(info,device); add(info,connection,4)
        targetRow.addView(info,LinearLayout.LayoutParams(0,-2,1f))
        targetRow.addView(glyph("wifi",ink),LinearLayout.LayoutParams(dp(22),dp(22)).apply{marginEnd=dp(10)})
        targetRow.addView(glyph("chevron",muted),LinearLayout.LayoutParams(dp(16),dp(20)))
        add(target,targetRow); target.setOnClickListener{devices()}; target.isFocusable=true
        add(root,target,8)
        val now = card().apply { background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(0xff3a3025.toInt(),0xff24201d.toInt(),0xff151619.toInt())).apply { cornerRadius=dp(16).toFloat(); setStroke(dp(1),0xff514238.toInt()) } }
        val media = row()
        artwork = ImageView(this).apply { background=surface(0xff38312a.toInt(),bg,9); scaleType=ImageView.ScaleType.CENTER_CROP; clipToOutline=true; contentDescription="Okładka utworu" }
        val albumSize=if(resources.configuration.screenWidthDp<360) 106 else 116
        media.addView(artwork,LinearLayout.LayoutParams(dp(albumSize),dp(albumSize)).apply { marginEnd=dp(13) })
        val metadata = column()
        val tagRow=row()
        tagRow.addView(label("Teraz odtwarzane",12f,0xffd9ba94.toInt()),LinearLayout.LayoutParams(0,-2,1f))
        tagRow.addView(iconButton("more","Ustawienia",40){startActivity(Intent(this,MainActivity::class.java))})
        add(metadata,tagRow)
        title=label("Brak utworu",19f,ink,true).apply { maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END }
        artist=label("",14f,muted).apply { maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END }
        add(metadata,title); add(metadata,artist,5)
        media.addView(metadata,LinearLayout.LayoutParams(0,-2,1f))
        add(now,media,2)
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
        add(now,progress,10)
        val clockRow=row()
        times=label("--",11f,ink); rightTime=label("--",11f,ink)
        clockRow.addView(times,LinearLayout.LayoutParams(0,-2,1f)); clockRow.addView(rightTime)
        add(now,clockRow)
        val controls=row().apply{gravity=Gravity.CENTER}
        prev=iconButton("prev","Poprzedni utwór",52){transport("SKIP_PREVIOUS")}
        play=iconButton("play","Odtwórz lub wstrzymaj",68,true){transport(if(isPlaying()) "PAUSE" else "PLAY")}
        next=iconButton("next","Następny utwór",52){transport("SKIP_NEXT")}
        controls.addView(prev)
        controls.addView(play,LinearLayout.LayoutParams(dp(68),dp(68)).apply{marginStart=dp(21);marginEnd=dp(21)})
        controls.addView(next); add(now,controls,10)
        add(root,now,10)
        val shortcuts=row()
        weighted(shortcuts,tile("transfer","Transfer"){openMusic()})
        weighted(shortcuts,tile("queue","Kolejka"){openMusic()})
        weighted(shortcuts,tile("volume","Głośność"){volumeCard.visibility=if(volumeCard.visibility==View.VISIBLE) View.GONE else View.VISIBLE})
        weighted(shortcuts,tile("device","Urządzenia"){devices()})
        add(root,shortcuts,10)
        volumeCard=card()
        volumeText=label("GŁOŚNOŚĆ  --",13f,amber,true); add(volumeCard,volumeText)
        volume=seek()
        volume.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar:SeekBar) { adjusting=true }
            override fun onProgressChanged(bar:SeekBar,value:Int,fromUser:Boolean) {
                if (fromUser) state.optJSONObject("hostVolume")?.let { v -> showVolumeText(v,v.optInt("minimum")+value) }
            }
            override fun onStopTrackingTouch(bar:SeekBar) {
                adjusting=false
                val min=state.optJSONObject("hostVolume")?.optInt("minimum") ?: 0
                queuedVolume=selected() to (min+bar.progress)
                drainVolume()
            }
        })
        add(volumeCard,volume,4); add(root,volumeCard,8); volumeCard.visibility=View.GONE
        val qCard=card()
        val qHeader=row()
        qHeader.addView(glyph("queue",ink),LinearLayout.LayoutParams(dp(20),dp(20)).apply{marginEnd=dp(8)})
        queueHeading=label("Następne utwory",14f,ink,true)
        qHeader.addView(queueHeading,LinearLayout.LayoutParams(0,-2,1f))
        qHeader.addView(iconButton("chevron","Kolejka w MYM",40){openMusic()})
        add(qCard,qHeader); queue=column(); add(qCard,queue,4); add(root,qCard,10)
        val radioCard=row().apply {
            background=surface(0xff49382c.toInt(),0xff211d1e.toInt(),14,0xff574337.toInt())
            setPadding(dp(13),dp(12),dp(13),dp(12))
        }
        radioCard.addView(glyph("radio"),LinearLayout.LayoutParams(dp(35),dp(35)).apply{marginEnd=dp(13)})
        val radioInfo=column()
        add(radioInfo,label("Relax Radio",16f,ink,true))
        add(radioInfo,label("Muzyka do relaksu i odpoczynku",11f,0xffc7b7aa.toInt()),4)
        radioCard.addView(radioInfo,LinearLayout.LayoutParams(0,-2,1f))
        radioCard.addView(iconButton("play","Wybierz stację",44,true){radio()})
        radioCard.setOnClickListener{radio()}; add(root,radioCard,10)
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
    private fun drainVolume() {
        if (!running || volumePending) return
        val change=queuedVolume ?: return
        queuedVolume=null
        volumePending=true
        worker.execute {
            val result=runCatching { remote.call(req("VOLUME_SET").put("player",change.first).put("volume",change.second)) }
            val fresh=runCatching { snapshot() }.getOrNull()
            main.post {
                volumePending=false
                if (!running) return@post
                fresh?.let { render(it) }
                error.text=result.exceptionOrNull()?.message ?: result.getOrNull()?.let { if(it.optBoolean("ok")) "" else it.optString("error","Nie udało się ustawić głośności") }.orEmpty()
                drainVolume()
            }
        }
    }
    private fun showVolumeText(v:JSONObject,value:Int) {
        val min=v.optInt("minimum"); val max=v.optInt("maximum",15); val limit=v.optInt("limit",max)
        val pct=if(max>min) ((value-min)*100/(max-min)).coerceIn(0,100) else 0
        volumeText.text="GŁOŚNOŚĆ  "+pct+"%"+if(limit<max) "  ·  LIMIT "+v.optInt("limitPercent",100)+"%" else ""
    }
    private val poll=object:Runnable {
        override fun run() {
            if(!running) return
            if(!busy && !commandPending && !volumePending && queuedVolume==null) {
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
        device.text=s.optString("deviceName",if(id.isEmpty()) deviceName(this) else getSharedPreferences("lan_client",MODE_PRIVATE).getString("last_name.$id","Odtwarzacz Wi-Fi").orEmpty())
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
        play.setImageDrawable(icon(if(isPlaying()) "pause" else "play",if(ready) ink else muted)); play.isEnabled=ready
        prev.isEnabled=ready && !radio && (actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS)!=0L
        next.isEnabled=ready && !radio && (actions and PlaybackState.ACTION_SKIP_TO_NEXT)!=0L
        val dur=clock?.optLong("duration") ?: 0L
        val pos=clock?.optLong("position",-1) ?: -1L
        progress.isEnabled=ready && !radio && dur>0 && (actions and PlaybackState.ACTION_SEEK_TO)!=0L
        if(!seeking) progress.progress=if(dur>0 && !radio) (pos.coerceIn(0,dur)*1000/dur).toInt() else 0
        times.text=if(radio) "NA ŻYWO" else fmt(pos)
        rightTime.text=if(radio || dur<=0) "" else "-"+fmt((dur-pos.coerceAtLeast(0)).coerceAtLeast(0))
        prev.alpha=if(prev.isEnabled) 1f else .38f; next.alpha=if(next.isEnabled) 1f else .38f
        play.alpha=if(ready) 1f else .58f
        if(running) RemoteMediaService.reconcile(this,s)
        val v=s.optJSONObject("hostVolume")
        volume.isEnabled=ok && v!=null
        if(v!=null && !adjusting && !volumePending && queuedVolume==null) {
            val min=v.optInt("minimum"); val max=v.optInt("maximum",15); val limit=v.optInt("limit",max)
            volume.max=(limit-min).coerceAtLeast(0); volume.progress=(v.optInt("volume")-min).coerceIn(0,volume.max)
            showVolumeText(v,v.optInt("volume"))
        } else if(v==null) volumeText.text="GŁOŚNOŚĆ  —"
        val rows=s.optJSONArray("items")
        val upcoming=if(rows==null || !ok || radio) emptyList() else (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.dropWhile { !it.optBoolean("current") }.drop(1)
        val sig=upcoming.take(3).joinToString("|") { it.optString("id")+it.optString("title")+it.optString("artist") }
        if(queue.tag!=sig) {
            queue.tag=sig; queue.removeAllViews()
            if(upcoming.isEmpty()) add(queue,label("Brak dostępnej kolejki",12f,muted),3)
            upcoming.take(3).forEach { entry ->
                val r=row()
                val img=glyph("wave").apply{background=surface(radius=6);clipToOutline=true;scaleType=ImageView.ScaleType.CENTER_CROP}
                r.addView(img,LinearLayout.LayoutParams(dp(39),dp(39)).apply{marginEnd=dp(10)})
                val labels=column()
                add(labels,label(entry.optString("title"),14f,ink,true).apply{maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
                add(labels,label(entry.optString("artist"),11f,muted).apply{maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END},3)
                r.addView(labels,LinearLayout.LayoutParams(0,-2,1f))
                val duration=entry.optLong("duration",-1L)
                if(duration>0) r.addView(label(fmt(duration),11f,muted))
                add(queue,r,8)
                fetchArt(entry.optString("videoId")) { bmp -> img.setImageBitmap(bmp) }
            }
        }
        queueHeading.text="Następne utwory"+if(upcoming.isNotEmpty()) " · "+upcoming.size else ""
        loadArt(if(ok && !radio) item?.optString("videoId").orEmpty() else "")
    }
    private fun fetchArt(key:String, callback:(android.graphics.Bitmap)->Unit) {
        if(!key.matches(Regex("[A-Za-z0-9_-]{11}"))) return
        thumbs.get(key)?.let{callback(it);return}
        artworkWorker.execute {
            val bitmap=runCatching {
                val c=java.net.URL("https://i.ytimg.com/vi/"+key+"/mqdefault.jpg").openConnection() as java.net.HttpURLConnection
                try { c.connectTimeout=4000; c.readTimeout=4000; c.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) } } finally { c.disconnect() }
            }.getOrNull()
            if(bitmap!=null) main.post { thumbs.put(key,bitmap); if(running) callback(bitmap) }
        }
    }
    private fun loadArt(key:String) {
        if(key==artKey) return
        artKey=key; artwork.setImageDrawable(icon("wave",0xff8b7154.toInt()))
        fetchArt(key) { if(artKey==key) artwork.setImageBitmap(it) }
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
                android.app.AlertDialog.Builder(this).setTitle("Urządzenia")
                    .setItems(display.toTypedArray()) { _, i ->
                          val target = ids[i]
                          if(target != active) command {
                              check(selected() == active) { "Odtwarzacz został zmieniony." }
                              val request = if(target.isEmpty()) req("LAN_LOCAL") else req("LAN_SELECT").put("player",target)
                              val result = remote.call(request)
                              if(result.optBoolean("ok")) RemoteMediaService.reconcile(this, result)
                              result
                          }
                      }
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
        super.onStart(); running=true; artKey="-" ; if(::queue.isInitialized) queue.tag=null
        if(pairingCapability(this)!=null) local=LocalPlayer(this).also { runCatching { it.bind() } }
        RemoteMediaService.reconcile(this)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !getSharedPreferences("mcc_ui",MODE_PRIVATE).getBoolean("asked_notifications",false)) {
            getSharedPreferences("mcc_ui",MODE_PRIVATE).edit().putBoolean("asked_notifications",true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),270)
        }
        main.post(poll)
    }
    override fun onStop() {
        running=false; queuedVolume=null; main.removeCallbacks(poll)
        local?.let { runCatching { it.close() } }; local=null
        super.onStop()
    }
    override fun onDestroy() { worker.shutdownNow(); artworkWorker.shutdownNow(); super.onDestroy() }
}
