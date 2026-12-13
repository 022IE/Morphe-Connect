package pl.morpheconnect.companion
import android.app.Activity
import android.os.Bundle
import android.widget.TextView
class MainActivity: Activity() {
 private var bridge:BridgeClient?=null
 override fun onDestroy(){bridge?.close();super.onDestroy()}
 override fun onCreate(savedInstanceState: Bundle?) {
 super.onCreate(savedInstanceState)
 val cap=intent.getStringExtra("cap")
 val valid=intent.action=="app.morphe.jam.PAIR" && callingPackage=="app.morphe.android.apps.youtube.music" && cap!=null && cap.matches(Regex("[0-9a-f]{64}"))
 if(valid) { getSharedPreferences("pair",0).edit().putString("cap",cap).apply(); setResult(RESULT_OK) }
 val status=TextView(this).apply { text=if(valid) "Paired — diagnostic mode" else "Pair from Morphe Jam settings" }
 setContentView(status)
 if(getSharedPreferences("pair",0).contains("cap")) { bridge=BridgeClient(this); bridge?.probe { line -> android.util.Log.i("ConnectCompanion",line); runOnUiThread { status.append("\\n"+line) } } }
 }
}
