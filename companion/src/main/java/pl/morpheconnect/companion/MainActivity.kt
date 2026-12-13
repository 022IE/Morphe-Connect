package pl.morpheconnect.companion
import android.app.Activity
import android.os.Bundle
import android.widget.TextView
class MainActivity: Activity() {
 override fun onCreate(savedInstanceState: Bundle?) {
 super.onCreate(savedInstanceState)
 val cap=intent.getStringExtra("cap")
 val valid=intent.action=="app.morphe.jam.PAIR" && callingPackage=="app.morphe.android.apps.youtube.music" && cap!=null && cap.matches(Regex("[0-9a-f]{64}"))
 if(valid) { getSharedPreferences("pair",0).edit().putString("cap",cap).apply(); setResult(RESULT_OK) }
 setContentView(TextView(this).apply { text=if(valid) "Paired — diagnostic mode" else "Pair from Morphe Jam settings" })
 }
}
