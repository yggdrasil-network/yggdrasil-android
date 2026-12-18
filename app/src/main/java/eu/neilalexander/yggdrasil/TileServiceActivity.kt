package eu.neilalexander.yggdrasil

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class TileServiceActivity : ComponentActivity() {
    private val requestPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) startVpn()
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return

        val permission = VpnService.prepare(this)
        if (permission != null) {
            requestPermission.launch(permission)
        } else {
            startVpn()
            finish()
        }
    }

    private fun startVpn() {
        startService(Intent(this, PacketTunnelProvider::class.java).apply {
            action = PacketTunnelProvider.ACTION_START
        })
    }
}
