package pl.morpheconnect.companion
import android.content.*
import android.os.*
import org.json.JSONObject
import java.util.concurrent.Executors
class BridgeClient(private val context: Context) {
 private val worker=Executors.newSingleThreadExecutor()
 private var bound=false
 private var connection: ServiceConnection?=null
 fun probe(report:(String)->Unit) {
 val cap=context.getSharedPreferences("pair",0).getString("cap",null)
 if(cap==null){report("Not paired");return}
 val c=object:ServiceConnection {
 override fun onServiceConnected(name:ComponentName, service:IBinder) {
 worker.execute {
 try {
 fun call(request:JSONObject):JSONObject {
 val op=request.getString("op")
 val data=Parcel.obtain(); val reply=Parcel.obtain()
 try {
 data.writeInterfaceToken("app.morphe.jam.ipc.IJamBridge")
 data.writeString(cap); data.writeString(request.toString())
 check(service.transact(IBinder.FIRST_CALL_TRANSACTION,data,reply,0))
 reply.readException()
 val result=JSONObject(reply.readString() ?: "{}")
 val status = "$op ok=" + result.optBoolean("ok") + " items=" +
     (result.optJSONArray("items")?.length() ?: 0)
 report(if (result.optBoolean("ok")) status else "$status error=" + result.optString("error"))
 return result
 } finally {data.recycle();reply.recycle()}
 }
 call(JSONObject().put("op","HELLO"))
 val initial=call(JSONObject().put("op","SNAPSHOT"))
 val source = (context as? android.app.Activity)?.intent
 if (source?.component?.className == "pl.morpheconnect.companion.BridgeTest" &&
     source.getBooleanExtra("test_controls", false)) {
     fun current(snapshot: JSONObject): JSONObject {
         val items = snapshot.getJSONArray("items")
         return (0 until items.length()).map(items::getJSONObject).first { it.optBoolean("current") }
     }
     fun command(op: String, item: JSONObject? = null, playing: Boolean? = null): JSONObject {
         val request = JSONObject().put("op", op).put("id", java.util.UUID.randomUUID().toString())
         if (item != null) request.put("item", item.getString("id")).put("videoId", item.getString("videoId"))
         if (playing != null) request.put("playing", playing)
         return call(request)
     }
     fun snapshot() = call(JSONObject().put("op", "SNAPSHOT"))
     val original = current(initial)
     try {
         check(command("PLAY", original, true).optBoolean("ok"))
         Thread.sleep(2500)
         report("CONTROL PLAY clock=" + snapshot().optJSONObject("clock"))
         check(command("SKIP_NEXT").optBoolean("ok"))
         Thread.sleep(2500)
         check(current(snapshot()).getString("id") != original.getString("id"))
         report("CONTROL NEXT PASS")
         check(command("SKIP_PREVIOUS").optBoolean("ok"))
         Thread.sleep(2500)
         check(current(snapshot()).getString("id") == original.getString("id"))
         report("CONTROL PREVIOUS PASS")
     } finally {
         val now = current(snapshot())
         command("PLAY", now, false)
         Thread.sleep(1000)
         report("CONTROL PAUSE clock=" + snapshot().optJSONObject("clock"))
     }
 }

 } catch(e:Exception){report("Bridge error: "+e.javaClass.simpleName)}
 }
 }
 override fun onServiceDisconnected(name:ComponentName){report("Disconnected")}
 override fun onNullBinding(name:ComponentName){report("Jam service disabled")}
 }
 connection=c
 try {bound=context.bindService(Intent().setComponent(ComponentName("app.morphe.android.apps.youtube.music","app.morphe.extension.music.patches.jam.JamBridgeService")),c,Context.BIND_AUTO_CREATE);if(!bound)report("Service unavailable")}catch(e:Exception){report("Bind error: "+e.javaClass.simpleName)}
 }
 fun close(){if(bound)connection?.let{context.unbindService(it)};bound=false;worker.shutdownNow()}
}
