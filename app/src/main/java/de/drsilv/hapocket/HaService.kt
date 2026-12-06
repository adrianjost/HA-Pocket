package de.drsilv.hapocket

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager

/**
 * Läuft dauerhaft im Vordergrund (mit Benachrichtigung), damit Android Home Assistant nicht beendet.
 * Ablauf: falls nötig einrichten → Home Assistant starten → bei Absturz neu starten.
 */
class HaService : Service() {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_ZIGBEE = "zigbee"
        private const val CHANNEL = "ha"
        private const val NOTIF_ID = 1

        @Volatile var running = false
            private set

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, HaService::class.java).setAction(ACTION_START))
        }

        /** Zigbee-Teil (Mosquitto + Zigbee2MQTT) dazuschalten, z. B. direkt nach dem Flashen. */
        fun zigbee(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, HaService::class.java).setAction(ACTION_ZIGBEE))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, HaService::class.java).setAction(ACTION_STOP))
        }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var paths: Paths
    private var worker: Thread? = null
    private var process: Process? = null
    private var installer: ImageInstaller? = null
    private var zigbee: Zigbee? = null
    private var matter: Matter? = null

    /** Matter-Server (nur WLAN-Geräte) dazuschalten, falls eingeschaltet. */
    @Synchronized private fun startMatterIfEnabled() {
        if (stopping || !Matter.enabled(paths) || !paths.installedMarker.exists()) return
        val m = matter ?: Matter(paths).also { matter = it }
        if (!m.running) m.start()
    }

    /** Vom Schalter in Home Assistant (LocalApi POST /matter?on=). */
    private fun setMatter(on: Boolean) {
        Matter.setEnabled(paths, on)
        AppLog.i("Matter: ${if (on) "eingeschaltet" else "ausgeschaltet"}")
        if (on) startMatterIfEnabled() else matter?.stop()
    }

    @Synchronized private fun startZigbeeIfEnabled() {
        if (stopping || !Zigbee.enabled(paths) || !paths.installedMarker.exists()) return
        val z = zigbee ?: Zigbee(applicationContext, paths).also { zigbee = it }
        if (z.running) z.restartZ2m() else z.start()
    }
    @Volatile private var stopping = false
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var multicast: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        paths = Paths(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Home Assistant", NotificationManager.IMPORTANCE_LOW))
        AppLog.listenStatus(statusListener)
        // Schnittstelle für die Home-Assistant-Erweiterung (Update, Sensoren, Knöpfe)
        api = LocalApi(
            applicationContext, paths,
            onUpdate = { requestUpdate() },
            onRestartZigbee = { zigbee?.restartZ2m() },
            onMatter = { on -> setMatter(on) },
            onRestartMatter = { matter?.restart() },
            updateRunning = { updating },
        ).also { it.start() }
        // Weckwort (standardmäßig aus): Bildschirm wecken, kurz piepen und – wenn Home Assistant mithört –
        // die Frage aufnehmen (Voice). Sonst nur die Animation.
        WakeWord.onDetected = { label ->
            if (WakeWord.wakeScreen(applicationContext)) Screen.turnOn(applicationContext)
            val asking = Voice.begin(applicationContext, label)   // stellt auch die gewählte Lautstärke ein
            if (WakeWord.beepOn(applicationContext)) WakeWord.beep()
            if (!asking) Screen.wakeAnimation()
        }
        WakeWord.start(applicationContext)
        try { Motion.init(applicationContext) } catch (e: Exception) { AppLog.e("Bewegungsmelder: Start fehlgeschlagen", e) }
        try { LightSensor.start(applicationContext) } catch (e: Exception) { AppLog.e("Helligkeit: Sensor nicht verfügbar", e) }
        try { Clock.schedule(applicationContext) } catch (e: Exception) { AppLog.e("Wecker: Planen fehlgeschlagen", e) }
    }

    private var api: LocalApi? = null
    @Volatile private var updateRequested = false
    @Volatile private var updating = false

    /** Home Assistant sauber beenden; die Schleife in [runLoop] spielt danach die neue Version ein. */
    private fun requestUpdate() {
        if (updating || updateRequested) return
        if (worker?.isAlive != true) { AppLog.i("Update: Home Assistant läuft nicht – bitte zuerst starten"); return }
        updateRequested = true
        updating = true
        AppLog.setStatus("Update: Home Assistant wird beendet…")
        val pids = haPids()
        pids.forEach { android.os.Process.sendSignal(it, 15) }
        if (pids.isEmpty()) process?.destroy()
    }

    /** Neues Image holen. /config (Einstellungen) bleibt, das Programm wird ersetzt. */
    private fun doUpdate(inst: ImageInstaller, proot: Proot) {
        try {
            AppLog.setStatus("Update: lade neue Version von Home Assistant…")
            zigbee?.let { z ->
                z.stop()
                var i = 0
                while (z.running && i++ < 60) Thread.sleep(500)
            }
            matter?.let { m ->
                m.stop()
                var i = 0
                while (m.running && i++ < 60) Thread.sleep(500)
            }
            paths.installedMarker.delete()
            inst.install()
            proot.writeHelperScripts()
            IntegrationInstaller.install(applicationContext, paths)
            AppLog.i("Update: fertig")
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Throwable) {
            AppLog.e("Update fehlgeschlagen – beim nächsten Start wird es fortgesetzt", e)
            AppLog.setStatus("Update unterbrochen: " + Requirements.explain(e))
        } finally {
            updating = false
            api?.checkNow()
        }
        startZigbeeIfEnabled()
        startMatterIfEnabled()
    }

    private val statusListener: (String) -> Unit = { s ->
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(s))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, notification(AppLog.status))
        if (worker?.isAlive != true) {
            stopping = false
            running = true
            acquireLocks()
            worker = Thread({ runLoop() }, "ha-worker").apply { start() }
        } else if (intent?.action == ACTION_ZIGBEE) {
            Thread({ startZigbeeIfEnabled() }, "zigbee-start").start()
        }
        return START_STICKY
    }

    private fun runLoop() {
        try {
            val inst = ImageInstaller(paths).also { installer = it }
            if (!inst.isInstalled()) {
                AppLog.i("Erster Start – Home Assistant wird eingerichtet. Das dauert eine Weile.")
                inst.install()
            }
            val proot = Proot(paths)
            proot.writeHelperScripts()
            killLeftovers()
            IntegrationInstaller.install(applicationContext, paths)
            startZigbeeIfEnabled()
            startMatterIfEnabled()

            var crashes = 0
            while (!stopping) {
                // Nach einem abgebrochenen Update fehlt die Markierung – dann erst fertig einrichten
                if (!inst.isInstalled()) { AppLog.i("Einrichtung wird fortgesetzt"); inst.install(); proot.writeHelperScripts() }
                AppLog.setStatus("Home Assistant startet…")
                val started = System.currentTimeMillis()
                val code = runHa(proot)
                if (stopping) break
                if (updateRequested) {
                    updateRequested = false
                    doUpdate(inst, proot)
                    continue
                }
                val ranFor = (System.currentTimeMillis() - started) / 1000
                if (code == 100) { // HA möchte neu starten (Oberfläche: "Home Assistant neu starten")
                    AppLog.i("Home Assistant startet auf eigenen Wunsch neu")
                    continue
                }
                if (code == 0) { // sauber heruntergefahren (Aktion homeassistant.stop) → aus bleiben
                    AppLog.i("Home Assistant wurde heruntergefahren")
                    stopping = true
                    zigbee?.stop()
                    matter?.stop()
                    main.post { releaseLocks(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
                    break
                }
                AppLog.e("Home Assistant beendet (Code $code) nach ${ranFor}s")
                crashes = if (ranFor > 300) 0 else crashes + 1
                if (crashes >= 5) {
                    AppLog.setStatus("Home Assistant stürzt immer wieder ab – bitte Protokoll ansehen")
                    break
                }
                val wait = 5L * crashes
                AppLog.i("Neustart in ${wait}s")
                Thread.sleep(wait * 1000)
            }
        } catch (e: InterruptedException) {
            AppLog.i("Abgebrochen")
        } catch (e: java.io.InterruptedIOException) {
            AppLog.i("Abgebrochen")
        } catch (e: Throwable) {
            AppLog.e("Fehler im Ablauf", e)
            AppLog.setStatus(Requirements.explain(e))
        } finally {
            if (stopping && AppLog.status != "Gestoppt") AppLog.setStatus("Gestoppt")
            running = false
        }
    }

    private fun runHa(proot: Proot): Int {
        val cmd = proot.command(listOf("python3", "-m", "homeassistant", "--config", "/config"))
        AppLog.i("Starte: python3 -m homeassistant --config /config")
        val pb = ProcessBuilder(cmd).redirectErrorStream(true).directory(paths.files)
        pb.environment().putAll(proot.hostEnv())
        val p = pb.start()
        process = p
        watchReady(p)
        p.inputStream.bufferedReader().useLines { lines -> for (line in lines) AppLog.raw(line) }
        return p.waitFor()
    }

    /** Meldet "Home Assistant läuft", sobald die Oberfläche antwortet (HA schreibt das nicht ins Protokoll). */
    private fun watchReady(p: Process) {
        Thread({
            while (p.isAlive && !stopping) {
                try {
                    val c = java.net.URL("http://127.0.0.1:8123/manifest.json").openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 2000; c.readTimeout = 4000
                    val code = c.responseCode
                    c.disconnect()
                    if (code in 200..499) {
                        if (p.isAlive && !stopping) AppLog.setStatus("Home Assistant läuft")
                        return@Thread
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(3000) } catch (_: InterruptedException) { return@Thread }
            }
        }, "ha-ready").apply { isDaemon = true; start() }
    }

    /** Beendet eine übrig gebliebene HA-Instanz (z. B. nach App-Update), sonst verweigert HA den Start. */
    private fun killLeftovers() {
        if (haPids().isEmpty()) return
        AppLog.i("Alte Home-Assistant-Instanz läuft noch – wird beendet")
        haPids().forEach { android.os.Process.sendSignal(it, 15) }
        val end = System.currentTimeMillis() + 45_000
        while (haPids().isNotEmpty() && System.currentTimeMillis() < end) Thread.sleep(500)
        haPids().forEach { android.os.Process.sendSignal(it, 9) }
    }

    private fun shutdown() {
        stopping = true
        installer?.cancelled = true
        AppLog.setStatus("Wird gestoppt…")
        Thread {
            process?.let { p ->
                // SIGTERM direkt an Python, damit HA sauber herunterfährt (Datenbank schließen usw.).
                // p.destroy() träfe nur proot, das Python dann hart beendet.
                val pids = haPids()
                pids.forEach { android.os.Process.sendSignal(it, 15) }
                AppLog.i("Stopp-Signal an Home Assistant gesendet (${pids.size} Prozess(e))")
                if (pids.isEmpty() || !p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.destroy()
                    if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly()
                }
                haPids().forEach { android.os.Process.sendSignal(it, 9) } // nichts darf übrig bleiben
            }
            try { zigbee?.stop() } catch (_: Exception) {}
            try { matter?.stop() } catch (_: Exception) {}
            worker?.interrupt()
            releaseLocks()
            running = false
            if (AppLog.status != "Gestoppt") AppLog.setStatus("Gestoppt")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }.start()
    }

    /** Prozess-Nummern des laufenden Home Assistant (python3 -m homeassistant). */
    private fun haPids(): List<Int> =
        (java.io.File("/proc").listFiles() ?: emptyArray()).mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val cmd = try { java.io.File(dir, "cmdline").readText().split('\u0000') } catch (_: Exception) { return@mapNotNull null }
            if (cmd.firstOrNull()?.contains("python") == true && "homeassistant" in cmd) pid else null
        }

    override fun onDestroy() {
        try { api?.stop() } catch (_: Exception) {}
        try { WakeWord.stop() } catch (_: Exception) {}
        try { WriteMeter.save(this) } catch (_: Exception) {}
        try { Motion.stop() } catch (_: Exception) {}
        AppLog.unlistenStatus(statusListener)
        releaseLocks()
        super.onDestroy()
    }

    private fun acquireLocks() {
        val pm = getSystemService(PowerManager::class.java)
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HAPocket::ha").apply { setReferenceCounted(false); acquire() }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "HAPocket::wifi").apply { setReferenceCounted(false); acquire() }
        multicast = wm.createMulticastLock("HAPocket::mdns").apply { setReferenceCounted(false); acquire() } // für Geräte-Erkennung
    }

    private fun releaseLocks() {
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        try { multicast?.release() } catch (_: Exception) {}
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("HA-Pocket")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_hapocket)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
