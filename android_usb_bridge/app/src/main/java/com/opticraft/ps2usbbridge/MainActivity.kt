package com.opticraft.ps2usbbridge

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private companion object {
        const val ACTION_USB_PERMISSION = "com.opticraft.ps2usbbridge.USB_PERMISSION"
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnModeAuto: Button
    private lateinit var btnMode125: Button
    private lateinit var btnMode189: Button
    private lateinit var btnToggleEntities: Button
    private lateinit var btnToggleLowRam: Button
    private lateinit var btnClearCache: Button
    private lateinit var btnResetStats: Button
    private lateinit var btnDisconnect: Button
    private lateinit var usbManager: UsbManager
    private val uiHandler = Handler(Looper.getMainLooper())

    private val uiRefresh = object : Runnable {
        override fun run() {
            tvStatus.text = UsbBridgeService.statusText.get()
            val txKb = UsbBridgeService.txBytes.get() / 1024
            val rxKb = UsbBridgeService.rxBytes.get() / 1024
            val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val freeMb = mi.availMem / (1024 * 1024)
            tvStats.text = "الاتصالات: ${UsbBridgeService.activeSockets.get()} | " +
                "إرسال: ${txKb} KB | استقبال: ${rxKb} KB\n" +
                "حزم مترجمة: ${UsbBridgeService.translatedPackets.get()} | رام الهاتف الحر: ${freeMb} MB"
            tvLog.text = UsbBridgeService.getLogText()
            uiHandler.postDelayed(this, 350)
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val accessory: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
                    }
                    if (granted && accessory != null) {
                        startBridgeService(accessory)
                    } else {
                        UsbBridgeService.statusText.set("تم رفض إذن USB")
                        UsbBridgeService.addLog("تم رفض إذن USB")
                    }
                }
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    stopService(Intent(this@MainActivity, UsbBridgeService::class.java).apply {
                        action = UsbBridgeService.ACTION_STOP
                    })
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvStats = findViewById(R.id.tvStats)
        tvLog = findViewById(R.id.tvLog)
        btnModeAuto = findViewById(R.id.btnModeAuto)
        btnMode125 = findViewById(R.id.btnMode125)
        btnMode189 = findViewById(R.id.btnMode189)
        btnToggleEntities = findViewById(R.id.btnToggleEntities)
        btnToggleLowRam = findViewById(R.id.btnToggleLowRam)
        btnClearCache = findViewById(R.id.btnClearCache)
        btnResetStats = findViewById(R.id.btnResetStats)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        usbManager = getSystemService(USB_SERVICE) as UsbManager

        btnModeAuto.setOnClickListener {
            UsbBridgeService.protocolMode.set(UsbBridgeService.PROTO_AUTO)
            UsbBridgeService.addLog("الوضع: تلقائي (1.2.5 + 1.8.9)")
            updateOptionButtons()
        }
        btnMode125.setOnClickListener {
            UsbBridgeService.protocolMode.set(UsbBridgeService.PROTO_FORCE_125)
            UsbBridgeService.addLog("الوضع: إجبار 1.2.5 مباشر فقط")
            updateOptionButtons()
        }
        btnMode189.setOnClickListener {
            UsbBridgeService.protocolMode.set(UsbBridgeService.PROTO_FORCE_189)
            UsbBridgeService.addLog("الوضع: إجبار 1.8.9 مترجم فقط")
            updateOptionButtons()
        }

        btnToggleEntities.setOnClickListener {
            val next = !UsbBridgeService.translateEntities.get()
            UsbBridgeService.translateEntities.set(next)
            UsbBridgeService.addLog("اللاعبون والكيانات (1.8.9): ${if (next) "مفعّل" else "متوقف"}")
            updateOptionButtons()
        }

        btnToggleLowRam.setOnClickListener {
            val next = !UsbBridgeService.lowRamMode.get()
            UsbBridgeService.lowRamMode.set(next)
            UsbBridgeService.addLog("وضع توفير الرام: ${if (next) "مفعّل (384B)" else "متوقف (512B)"}")
            updateOptionButtons()
        }

        btnClearCache.setOnClickListener { UsbBridgeService.clearServerCache() }
        btnResetStats.setOnClickListener { UsbBridgeService.resetCounters() }

        btnDisconnect.setOnClickListener {
            startService(Intent(this, UsbBridgeService::class.java).apply {
                action = UsbBridgeService.ACTION_STOP
            })
        }

        updateOptionButtons()

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        handleAccessoryIntent(intent)
    }

    private fun updateOptionButtons() {
        val m = UsbBridgeService.protocolMode.get()
        btnModeAuto.alpha = if (m == UsbBridgeService.PROTO_AUTO) 1.0f else 0.5f
        btnMode125.alpha = if (m == UsbBridgeService.PROTO_FORCE_125) 1.0f else 0.5f
        btnMode189.alpha = if (m == UsbBridgeService.PROTO_FORCE_189) 1.0f else 0.5f

        val entOn = UsbBridgeService.translateEntities.get()
        btnToggleEntities.text = "اللاعبون والكيانات (1.8.9): ${if (entOn) "مفعّل" else "متوقف"}"

        val lowOn = UsbBridgeService.lowRamMode.get()
        btnToggleLowRam.text = "وضع توفير الرام (PS2 Slim): ${if (lowOn) "مفعّل" else "متوقف"}"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAccessoryIntent(intent)
    }

    private fun handleAccessoryIntent(intent: Intent?) {
        val attached: UsbAccessory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
        val target = attached ?: usbManager.accessoryList?.firstOrNull() ?: return

        if (usbManager.hasPermission(target)) {
            startBridgeService(target)
        } else {
            val pi = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            usbManager.requestPermission(target, pi)
        }
    }

    private fun startBridgeService(accessory: UsbAccessory) {
        val svcIntent = Intent(this, UsbBridgeService::class.java).apply {
            action = UsbBridgeService.ACTION_START
            putExtra(UsbBridgeService.EXTRA_ACCESSORY, accessory)
        }
        ContextCompat.startForegroundService(this, svcIntent)
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(uiRefresh)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(uiRefresh)
        super.onPause()
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }
}
