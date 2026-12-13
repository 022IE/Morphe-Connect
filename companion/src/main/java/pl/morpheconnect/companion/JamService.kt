package pl.morpheconnect.companion
import android.app.Service
import android.content.Intent
import android.os.*
import org.json.JSONObject
import java.security.MessageDigest
class JamService: Service() {
 private val descriptor="app.morphe.jam.ipc.IJamCompanion"
 private val binder=object: Binder() {
 init { attachInterface(null,descriptor) }
 override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
 if(code!=IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code,data,reply,flags)
 data.enforceInterface(descriptor)
 val packages=packageManager.getPackagesForUid(Binder.getCallingUid())
 if(packages?.singleOrNull()!="app.morphe.android.apps.youtube.music") throw SecurityException("Unpaired caller")
 val cap=data.readString() ?: ""
 val expected=getSharedPreferences("pair",0).getString("cap","") ?: ""
 if(expected.length!=64 || !MessageDigest.isEqual(expected.toByteArray(),cap.toByteArray())) throw SecurityException("Invalid capability")
 val raw=data.readString() ?: ""
 require(raw.length<=32768)
 val op=JSONObject(raw).optString("op")
 android.util.Log.i("ConnectCompanion","Authenticated operation: "+op.take(40))
 val supported=op=="HELLO" || op=="VIEW"
 val result=JSONObject().put("ok",supported)
 if(op=="VIEW") result.put("session",JSONObject().put("role","Idle"))
 if(!supported) result.put("error","Diagnostic mode: operation disabled")
 android.util.Log.i("ConnectCompanion","Response "+op.take(40)+" ok="+result.optBoolean("ok"))
 reply?.writeNoException(); reply?.writeString(result.toString())
 return true
 }
 }
 override fun onBind(intent:Intent):IBinder=binder
}
