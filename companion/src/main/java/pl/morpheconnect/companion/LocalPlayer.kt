package pl.morpheconnect.companion

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal const val MORPHE_PACKAGE = "app.morphe.android.apps.youtube.music"

internal fun pairingCapability(context: Context): String? =
    context.getSharedPreferences("pair", Context.MODE_PRIVATE).getString("cap", null)

internal class LocalPlayer(private val context: Context) : ServiceConnection {
    private val firstBinding = CountDownLatch(1)
    @Volatile private var binder: IBinder? = null
    private var bound = false

    fun bind() {
        check(DeviceRole.isHost) { "Lokalny odtwarzacz jest dostępny tylko na Note 4." }
        val component = ComponentName(
            MORPHE_PACKAGE, "app.morphe.extension.music.patches.jam.JamBridgeService"
        )
        bound = context.bindService(Intent().setComponent(component), this, Context.BIND_AUTO_CREATE)
        if (!bound) firstBinding.countDown()
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        binder = service
        firstBinding.countDown()
    }

    override fun onServiceDisconnected(name: ComponentName) {
        binder = null
    }

    override fun onNullBinding(name: ComponentName) {
        binder = null
        firstBinding.countDown()
    }

    override fun onBindingDied(name: ComponentName) {
        close()
        bind()
    }

    fun call(request: JSONObject): JSONObject {
        check(DeviceRole.isHost) { "Pilot nie steruje lokalnym odtwarzaniem." }
        firstBinding.await(3, TimeUnit.SECONDS)
        val service = checkNotNull(binder) { "Otwórz Morphe na odtwarzaczu i włącz Jam." }
        val cap = checkNotNull(pairingCapability(context)) { "Sparuj Companion z Morphe." }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken("app.morphe.jam.ipc.IJamBridge")
            data.writeString(cap)
            data.writeString(request.toString())
            check(service.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0))
            reply.readException()
            return JSONObject(checkNotNull(reply.readString()))
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun close() {
        binder = null
        if (bound) context.unbindService(this)
        bound = false
        firstBinding.countDown()
    }
}
