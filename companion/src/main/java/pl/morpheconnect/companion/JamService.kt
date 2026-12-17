package pl.morpheconnect.companion
import android.app.Service
import android.content.Intent
import android.os.*
import org.json.JSONObject
import java.security.MessageDigest
class JamService: Service() {
 private val remote by lazy { RemotePlayer.shared(this) }
 private val descriptor="app.morphe.jam.ipc.IJamCompanion"
 private val binder=object: Binder() {
 init { attachInterface(null,descriptor) }
 override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
 if(code!=IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code,data,reply,flags)
 data.enforceInterface(descriptor)
 val packages=packageManager.getPackagesForUid(Binder.getCallingUid())
 if(packages?.singleOrNull() != MORPHE_PACKAGE) throw SecurityException("Unpaired caller")
 val cap=data.readString() ?: ""
 val expected=getSharedPreferences("pair",0).getString("cap","") ?: ""
 if(expected.length!=64 || !MessageDigest.isEqual(expected.toByteArray(),cap.toByteArray())) throw SecurityException("Invalid capability")
 val raw=data.readString() ?: ""
 require(raw.length<=MAX_REQUEST)
 val request = JSONObject(raw)
 val op = request.optString("op")
 android.util.Log.i("ConnectCompanion","Authenticated operation: "+op.take(40))
 val result = when (op) {
     "HELLO" -> JSONObject().put("ok", true)
     "VIEW", "END", "PLAY", "SEEK", "SKIP_NEXT", "SKIP_PREVIOUS", "ADD", "PLAY_NEXT", "REMOVE", "MOVE", "PLAY_ENDPOINT",
     "LAN_LIST", "LAN_SELECT", "LAN_LOCAL", "LAN_SNAPSHOT", "LAN_CONTROL", "VOLUME_ADJUST", "VOLUME_SET", "LAN_TRANSFER", "LAN_TRANSFER_LOCAL", "LAN_RESUME_TRANSFER",
     "RADIO_STATUS", "RADIO_PLAY", "RADIO_PAUSE", "RADIO_STOP", "RADIO_RETURN_MUSIC", "SLEEP_SET", "SLEEP_CANCEL", "SLEEP_STATUS" -> try {
         val identity=Binder.clearCallingIdentity()
         try { remote.call(request) } finally { Binder.restoreCallingIdentity(identity) }
     } catch (e: IllegalArgumentException) {
         playerError(e.message ?: "Nieprawidłowe żądanie.")
     } catch (e: IllegalStateException) {
         playerError(e.message ?: "Odtwarzacz niedostępny.")
     } catch (_: Exception) {
         playerError("Nie można połączyć się z odtwarzaczem. Sprawdź Wi-Fi i kod parowania.")
     }
     else -> playerError("Nieobsługiwana operacja.")
 }
 if (op in setOf("VIEW","LAN_SELECT","LAN_LOCAL","END","LAN_TRANSFER","LAN_TRANSFER_LOCAL","LAN_RESUME_TRANSFER")) {
     val identity = Binder.clearCallingIdentity()
     try { RemoteMediaService.reconcile(this@JamService,result) } finally { Binder.restoreCallingIdentity(identity) }
 }
 android.util.Log.i("ConnectCompanion","Response "+op.take(40)+" ok="+result.optBoolean("ok"))
 reply?.writeNoException(); reply?.writeString(result.toString())
 return true
 }
 }
 override fun onBind(intent:Intent):IBinder=binder
 override fun onDestroy() { if (!RemoteMediaService.running) remote.close(); super.onDestroy() }
}
