package eu.neilalexander.yggdrasil

import android.content.Intent
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import androidx.core.content.edit
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.preference.PreferenceManager
import eu.neilalexander.yggdrasil.YggStateReceiver.Companion.YGG_STATE_INTENT
import mobile.PeersCallback
import mobile.Yggdrasil
import java.util.concurrent.atomic.AtomicBoolean


private const val TAG = "PacketTunnelProvider"
const val SERVICE_NOTIFICATION_ID = 1000

open class PacketTunnelProvider: VpnService() {
    companion object {
        const val STATE_INTENT = "eu.neilalexander.yggdrasil.PacketTunnelProvider.STATE_MESSAGE"

        const val ACTION_START = "eu.neilalexander.yggdrasil.PacketTunnelProvider.START"
        const val ACTION_STOP = "eu.neilalexander.yggdrasil.PacketTunnelProvider.STOP"
        const val ACTION_TOGGLE = "eu.neilalexander.yggdrasil.PacketTunnelProvider.TOGGLE"
        const val ACTION_CONNECT = "eu.neilalexander.yggdrasil.PacketTunnelProvider.CONNECT"
    }

    private var yggdrasil = Yggdrasil()
    private var started = AtomicBoolean()

    private lateinit var config: ConfigurationProxy

    private val mainHandler = Handler(Looper.getMainLooper())
    private var peerListener: PeerListener? = null

    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        config = ConfigurationProxy(applicationContext)
    }

    override fun onDestroy() {
        super.onDestroy()
        stop()
    }

    private var systemStarted = false
    val managedBySystem: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) isAlwaysOn else systemStarted

    fun updateUi() {
        peerListener?.updateUi()
    }

    override fun onRevoke() {
        // Revocation can arrive on a binder thread. Don't reconnect on a network change.
        PreferenceManager.getDefaultSharedPreferences(this).edit {
            putBoolean(PREF_KEY_ENABLED, false)
        }
        super.onRevoke()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val preferences = PreferenceManager.getDefaultSharedPreferences(this)
        val action = intent?.action
        // Before Android 10 we can only infer always-on from a system launch.
        val systemStart = intent != null && (action == null || action == SERVICE_INTERFACE)
        if (systemStart && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) systemStarted = true

        val enabled = preferences.getBoolean(PREF_KEY_ENABLED, false)
        val stopping = action == ACTION_STOP || (action == ACTION_TOGGLE && started.get())
        if (stopping && !managedBySystem) {
            preferences.edit { putBoolean(PREF_KEY_ENABLED, false) }
            if (started.get()) stop() else stopSelf(startId)
            return START_NOT_STICKY
        }

        // A delayed reconnect or sticky restart must not undo a manual stop.
        if ((intent == null || action == ACTION_CONNECT) && !enabled && !managedBySystem) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!start()) return START_NOT_STICKY
        if (!enabled) preferences.edit { putBoolean(PREF_KEY_ENABLED, true) }
        if (action == ACTION_CONNECT) yggdrasil.retryPeersNow()
        if (systemStart || stopping) updateUi()
        return START_STICKY
    }

    /**
     * Starts Yggdrasil and the VPN interface. Returns false if starting failed,
     * in which case the error has been reported and the service has stopped.
     */
    private fun start(): Boolean {
        if (!started.compareAndSet(false, true)) {
            return true
        }

        val notification = createServiceNotification(this, State.Enabled)
        startForeground(SERVICE_NOTIFICATION_ID, notification)

        // Acquire multicast lock
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("Yggdrasil").apply {
            setReferenceCounted(false)
            acquire()
        }

        val json = config.getJSON()
        Log.d(TAG, json.toString())

        // A bad value in the saved config must not crash the app: the config
        // would still be there on the next launch, so the app could never be
        // opened again to fix it. Report the problem and stop instead.
        val badPeers = findUnparseablePeers(json)
        if (badPeers.isNotEmpty()) {
            failStart(getString(R.string.start_error_unbracketed_ipv6, badPeers.joinToString("\n")))
            return false
        }
        try {
            yggdrasil.startJSON(config.getJSONByteArray())
        } catch (e: Exception) {
            failStart(e.message ?: e.toString())
            return false
        }

        try {
            establishVpn()
        } catch (e: Exception) {
            yggdrasil.stop()
            failStart(e.message ?: e.toString())
            return false
        }
        if (!started.get()) {
            // establishVpn() gave up and stopped the service
            return false
        }

        return true
    }

    private fun establishVpn() {
        val address = yggdrasil.addressString
        val builder = Builder()
            .addAddress(address, 7)
            .addRoute("200::", 7)
            // We do this to trick the DNS-resolver into thinking that we have "regular" IPv6,
            // and therefore we need to resolve AAAA DNS-records.
            // See: https://android.googlesource.com/platform/bionic/+/refs/heads/master/libc/dns/net/getaddrinfo.c#1935
            // and: https://android.googlesource.com/platform/bionic/+/refs/heads/master/libc/dns/net/getaddrinfo.c#365
            // If we don't do this the DNS-resolver just doesn't do DNS-requests with record type AAAA,
            // and we can't use DNS with Yggdrasil addresses.
            .addRoute("2000::", 128)
            .allowFamily(OsConstants.AF_INET)
            .allowBypass()
            .setMtu(yggdrasil.mtu.toInt())
            .setSession("Yggdrasil")
        // On Android API 29+ apps can opt-in/out to using metered networks.
        // If we don't set metered status of VPN it is considered as metered.
        // If we set it to false, then it will inherit this status from underlying network.
        // See: https://developer.android.com/reference/android/net/VpnService.Builder#setMetered(boolean)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val preferences = PreferenceManager.getDefaultSharedPreferences(this.baseContext)
        val serverString = preferences.getString(KEY_DNS_SERVERS, "")
        if (serverString!!.isNotEmpty()) {
            val servers = serverString.split(",")
            if (servers.isNotEmpty()) {
                servers.forEach {
                    try {
                        builder.addDnsServer(it)
                        Log.i(TAG, "Using DNS server $it")
                    } catch (e: IllegalArgumentException) {
                        Log.w(TAG, "Ignoring invalid DNS server \"$it\": ${e.message}")
                    }
                }
            }
        }
        if (preferences.getBoolean(KEY_ENABLE_CHROME_FIX, false)) {
            builder.addRoute("2001:4860:4860::8888", 128)
        }

        val parcel = builder.establish()
        if (parcel == null) {
            // VPN permission was lost. Don't retry on boot or network changes.
            preferences.edit { putBoolean(PREF_KEY_ENABLED, false) }
            stop()
            Toast.makeText(applicationContext, R.string.vpn_permission_required, Toast.LENGTH_LONG).show()
            return
        }

        // Go duplicates the descriptor and owns its copy until yggdrasil.stop().
        parcel.use { yggdrasil.takeOverTUN(it.fd) }
        val listener = PeerListener()
        // Registration also delivers the current count, including zero.
        yggdrasil.setPeersCallback(listener)
        peerListener = listener
        (application as GlobalApplication).activeVpn = this
    }

    private fun failStart(message: String) {
        Log.e(TAG, "Failed to start Yggdrasil: $message")
        started.set(false)

        // Turn the "enabled" switch off, so that we don't keep retrying the
        // same broken config on every boot or network change, and remember the
        // error so that MainActivity can show it the next time it is opened.
        PreferenceManager.getDefaultSharedPreferences(this.baseContext).edit(commit = true) {
            putBoolean(PREF_KEY_ENABLED, false)
            putString(PREF_KEY_START_ERROR, message)
        }

        (application as GlobalApplication).showVpnStopped(message)

        val intent = Intent(YGG_STATE_INTENT)
        intent.putExtra("state", STATE_DISABLED)
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

        Toast.makeText(applicationContext, getString(R.string.start_error_title), Toast.LENGTH_LONG).show()

        stopForeground(true)
        stopSelf()
        multicastLock?.release()
        multicastLock = null
    }

    fun stopForKeyChange() {
        // A network change must not restart the VPN. Android controls always-on restarts.
        PreferenceManager.getDefaultSharedPreferences(this).edit {
            putBoolean(PREF_KEY_ENABLED, false)
        }
        stop()
    }

    private fun stop() {
        if (!started.compareAndSet(true, false)) {
            return
        }

        peerListener = null
        (application as GlobalApplication).activeVpn = null
        yggdrasil.stop()

        (application as GlobalApplication).showVpnStopped()

        val intent = Intent(YGG_STATE_INTENT)
        intent.putExtra("state", STATE_DISABLED)
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)

        stopForeground(true)
        stopSelf()
        multicastLock?.release()
    }

    private inner class PeerListener : PeersCallback {
        private var connected: Boolean? = null
        private var snapshot: Intent? = null
        private val identity = Intent(STATE_INTENT).apply {
            putExtra("type", "state")
            putExtra("started", true)
            putExtra("ip", yggdrasil.addressString)
            putExtra("subnet", yggdrasil.subnetString)
        }

        override fun onPeersChanged(peers: Long) {
            mainHandler.post {
                // A callback already queued by Go can outlive this VPN session.
                if (peerListener !== this) return@post
                // Cache a new snapshot for each event, including the initial count.
                snapshot = Intent(identity).apply {
                    putExtra("peerCount", peers.toInt())
                    putExtra("peers", yggdrasil.peersJSON)
                }
                val nowConnected = peers > 0
                if (connected != nowConnected) {
                    connected = nowConnected
                    val state = if (nowConnected) STATE_CONNECTED else STATE_ENABLED
                    LocalBroadcastManager.getInstance(this@PacketTunnelProvider)
                        .sendBroadcastSync(Intent(YGG_STATE_INTENT).putExtra("state", state))
                }
                updateUi()
            }
        }

        fun updateUi() {
            val intent = snapshot ?: return
            if (!(application as GlobalApplication).needUiUpdates()) return
            LocalBroadcastManager.getInstance(this@PacketTunnelProvider).sendBroadcast(intent)
        }
    }
}
