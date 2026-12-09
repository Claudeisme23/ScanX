package com.scanx.app

import android.os.Bundle
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

/**
 * Wi-Fi transfer: while this screen is open (and only then), a browser on the same network can
 * download scans and send PDFs or images to ScanX. Leaving the screen stops the server.
 */
class WifiTransferActivity : LockedActivity(), WifiServer.Listener {

    private var server: WifiServer? = null
    /** Imports run one at a time and finish even if the screen closes. */
    private val imports = Executors.newSingleThreadExecutor()
    private lateinit var address: TextView
    private lateinit var pin: TextView
    private lateinit var received: TextView
    private val log = mutableListOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wifi)
        address = findViewById(R.id.address)
        pin = findViewById(R.id.pin)
        received = findViewById(R.id.received)
        findViewById<android.view.View>(R.id.backBtn).setOnClickListener { finish() }
    }

    override fun onUnlocked() {
        if (server != null) return
        val ip = WifiServer.localAddress()
        if (ip == null) {
            address.setText(R.string.wifi_no_network)
            pin.text = ""
            return
        }
        try {
            val s = WifiServer(applicationContext, this)
            val port = s.start()
            server = s
            address.text = "http://$ip:$port"
            pin.text = s.pin
        } catch (_: Exception) {
            address.setText(R.string.wifi_failed)
            pin.text = ""
        }
    }

    override fun onStop() {
        super.onStop()
        server?.stop()
        server = null
    }

    override fun onDestroy() {
        imports.shutdown()
        super.onDestroy()
    }

    override fun onReceived(file: File, name: String) {
        val app = applicationContext
        try { imports.execute {
            val ok = try {
                Importer.importFile(app, file, name)
                true
            } catch (_: Throwable) {
                false
            } finally {
                file.delete()
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                log.add(0, getString(if (ok) R.string.wifi_imported else R.string.wifi_import_failed, name))
                received.text = log.take(30).joinToString("\n")
            }
        } } catch (_: Exception) {
            file.delete()
        }
    }
}
