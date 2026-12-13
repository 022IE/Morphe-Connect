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
 for(op in listOf("HELLO","SNAPSHOT")){
 val data=Parcel.obtain(); val reply=Parcel.obtain()
 try {
 data.writeInterfaceToken("app.morphe.jam.ipc.IJamBridge")
 data.writeString(cap); data.writeString(JSONObject().put("op",op).toString())
 check(service.transact(IBinder.FIRST_CALL_TRANSACTION,data,reply,0))
 reply.readException()
 val result=JSONObject(reply.readString() ?: "{}")
 report("$op ok="+result.optBoolean("ok")+" items="+(result.optJSONArray("items")?.length() ?: 0))
 } finally {data.recycle();reply.recycle()}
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
