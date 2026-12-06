package de.drsilv.hapocket

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.BatteryManager
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom

/**
 * Brücke zwischen Home Assistant und der App.
 *
 * Die App bietet auf 127.0.0.1:[PORT] eine kleine Schnittstelle an (nur vom Handy selbst erreichbar,
 * zusätzlich mit Zugriffs-Token). Die mitgelieferte Home-Assistant-Erweiterung "hapocket" fragt
 * dort den Zustand ab und löst Aktionen aus (Update, Zigbee2MQTT neu starten).
 *
 *   GET  /status        Zustand als JSON
 *   POST /update        Home Assistant auf die neueste Version bringen
 *   POST /zigbee/restart
 *   POST /matter?on=1|0   Matter-Server ein/aus;  POST /matter/restart
 */
class LocalApi(
    private val ctx: Context,
    private val paths: Paths,
    private val onUpdate: () -> Unit,
    private val onRestartZigbee: () -> Unit,
    private val onMatter: (Boolean) -> Unit,
    private val onRestartMatter: () -> Unit,
    private val updateRunning: () -> Boolean,
) {
    companion object {
        const val PORT = 8765
        const val TOKEN_FILE = ".hapocket_token"   // liegt in /config, die Erweiterung liest es dort
        private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L
    }

    private var server: ServerSocket? = null
    @Volatile private var stopping = false
    @Volatile private var latestVersion: String? = null
    @Volatile private var lastCheck = 0L
    private var nsdListener: NsdManager.RegistrationListener? = null

    val token: String by lazy {
        val f = File(paths.config, TOKEN_FILE)
        paths.config.mkdirs()
        val old = try { f.readText().trim() } catch (_: Exception) { "" }
        if (old.length >= 32) old else {
            val b = ByteArray(24).also { SecureRandom().nextBytes(it) }
            b.joinToString("") { "%02x".format(it) }.also { f.writeText(it + "\n") }
        }
    }

    fun start() {
        token // anlegen, bevor Home Assistant startet
        Thread({ serve() }, "local-api").start()
        Thread({ checkLoop() }, "update-check").apply { isDaemon = true }.start()
        Thread({
            while (!stopping) {
                try { WriteMeter.sample(ctx) } catch (_: Exception) {}
                try { Thread.sleep(60_000) } catch (_: InterruptedException) { return@Thread }
            }
        }, "write-meter").apply { isDaemon = true }.start()
        announce()
    }

    fun stop() {
        stopping = true
        try { server?.close() } catch (_: Exception) {}
        Voice.detach()
        try { nsdListener?.let { ctx.getSystemService(NsdManager::class.java).unregisterService(it) } } catch (_: Exception) {}
    }

    /** Im Netz ankündigen, damit Home Assistant die Erweiterung als "Entdeckt" anbietet. */
    private fun announce() {
        try {
            val info = NsdServiceInfo().apply {
                serviceName = "HA-Pocket"
                serviceType = "_hapocket._tcp"
                port = PORT
            }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo) { AppLog.i("Erweiterung: im Netz angekündigt (${i.serviceName})") }
                override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { AppLog.i("Erweiterung: Ankündigung im Netz fehlgeschlagen (Code $code)") }
                override fun onServiceUnregistered(i: NsdServiceInfo) {}
                override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
            }
            nsdListener = l
            ctx.getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            AppLog.e("Erweiterung: Ankündigung im Netz nicht möglich", e)
        }
    }

    // ---------------------------------------------------------------- Update-Prüfung

    private fun installedVersion(): String =
        try { paths.installedMarker.readLines().getOrNull(1)?.trim().orEmpty() } catch (_: Exception) { "" }

    /** Fragt alle paar Stunden beim Server nach der neuesten Home-Assistant-Version (kleine Abfrage). */
    private fun checkLoop() {
        Thread.sleep(60_000)
        while (!stopping) {
            checkNow()
            try { Thread.sleep(CHECK_EVERY_MS) } catch (_: InterruptedException) { return }
        }
    }

    fun checkNow() {
        try {
            val v = ImageInstaller(paths).latestVersion()
            if (v.isNotEmpty()) {
                if (v != latestVersion && v != installedVersion()) AppLog.i("Update verfügbar: Home Assistant ${installedVersion()} → $v")
                latestVersion = v
            }
            lastCheck = System.currentTimeMillis()
        } catch (e: Exception) {
            AppLog.i("Update-Prüfung nicht möglich (${e.message})")
        }
        // App selbst: neue Version → Benachrichtigung „Update bereit“
        val known = AppUpdater.latestCode
        if (AppUpdater.check(ctx) && AppUpdater.latestCode != known) AppUpdater.notifyAvailable(ctx)
        AppUpdater.lastError?.let { AppLog.i("App-Update: $it") }
    }

    // ---------------------------------------------------------------- Zustand

    private fun status(): JSONObject {
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.let {
            val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0 && s > 0) l * 100 / s else null
        }
        val plugged = (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val temp = bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }
        val installed = installedVersion()
        return JSONObject()
            .put("app_version", try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { "?" })
            .put("ha_installed", installed)
            .put("ha_latest", latestVersion ?: installed)
            .put("update_running", updateRunning())
            .put("app_installed", AppUpdater.installedName(ctx))
            .put("app_latest", if (AppUpdater.latestCode > 0) AppUpdater.latestName else AppUpdater.installedName(ctx))
            .put("app_update_running", AppUpdater.busy)
            .put("app_update_error", AppUpdater.lastError ?: JSONObject.NULL)
            .put("written_today_mb", Math.round(WriteMeter.todayMb(ctx) * 10) / 10.0)
            .put("written_total_mb", Math.round(WriteMeter.totalMb(ctx)))
            .put("written_per_day_mb", WriteMeter.perDayMb(ctx)?.let { Math.round(it).toDouble() } ?: JSONObject.NULL)
            .put("storage_free_gb", Math.round(WriteMeter.freeGb(ctx) * 10) / 10.0)
            .put("storage_total_gb", Math.round(WriteMeter.totalGb(ctx) * 10) / 10.0)
            .put("battery_level", level ?: JSONObject.NULL)
            .put("battery_temperature", temp?.let { it / 10.0 } ?: JSONObject.NULL)
            .put("charging", plugged)
            .put("zigbee_enabled", Zigbee.enabled(paths))
            .put("zigbee_bluetooth", EspBridge.bleMac(ctx) != null)
            .put("esp_connected", BleLink.connected)
            .put("screen_on", Screen.isOn(ctx))
            .put("screen_brightness", Screen.brightness(ctx).let { if (it > 0) it else JSONObject.NULL })
            .put("screen_keep_on", Screen.keepOn(ctx))
            .put("screen_can_turn_off", Screen.canTurnOff(ctx))
            .put("panel_mode", Screen.panelMode(ctx))
            .put("standby", Screen.standby)
            .put("standby_auto", Screen.standbyAuto(ctx))
            .put("standby_after", Screen.standbyAfterMin(ctx))
            .put("standby_style", Screen.standbyStyle(ctx))
            .put("standby_date", Screen.standbyDate(ctx))
            .put("matter_enabled", Matter.enabled(paths))
            .put("matter_installed", Matter.installed(paths))
            .put("matter_url", "ws://127.0.0.1:${Matter.PORT}/ws")
            .put("mqtt_available", Zigbee.enabled(paths))
            .put("mqtt_lan", Zigbee.mqttLan(paths))
            .put("mqtt_users", org.json.JSONArray(Zigbee.mqttUsers(paths)))
            .put("mqtt_addresses", org.json.JSONArray(Zigbee.lanAddresses()))
            .put("wakeword", WakeWord.enabled(ctx))
            .put("wakeword_running", WakeWord.running)
            .put("wakeword_model", WakeWord.model(ctx))
            .put("wakeword_models", org.json.JSONArray(WakeWord.models(ctx)))
            .put("wakeword_mic", WakeWord.hasMic(ctx))
            .put("wakeword_error", WakeWord.lastError ?: JSONObject.NULL)
            .put("wakeword_last", if (WakeWord.lastDetected > 0) WakeWord.lastDetected / 1000 else JSONObject.NULL)
            .put("wakeword_labels", JSONObject(WakeWord.labels(ctx)))
            .put("wakeword_custom", org.json.JSONArray(WakeWord.customModels(ctx)))
            .put("wakeword_cutoff", WakeWord.cutoff(ctx).toDouble())
            .put("wakeword_beep", WakeWord.beepOn(ctx))
            .put("wakeword_wake", WakeWord.wakeScreen(ctx))
            .put("wakeword_anim", WakeWord.animation(ctx))
            .put("voice", Voice.enabled(ctx))
            .put("voice_connected", Voice.connected)
            .put("voice_state", Voice.state.name.lowercase())
            .put("voice_volume", Voice.volume(ctx))
            .put("wakeword_anim_custom", WakeAnimation.customFile(paths) != null)
            .put("clock", Clock.status(ctx))
            .put("motion", Motion.status(ctx))
            .put("light_available", LightSensor.available)
            .put("light_lux", LightSensor.rounded() ?: JSONObject.NULL)
    }

    // ---------------------------------------------------------------- kleiner HTTP-Server

    private fun serve() {
        val s = try {
            ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            AppLog.e("Erweiterung: Port $PORT ist belegt", e); return
        }
        server = s
        while (!stopping) {
            val c = try { s.accept() } catch (_: Exception) { break }
            Thread({ try { handle(c) } catch (_: Exception) {} finally { try { c.close() } catch (_: Exception) {} } }, "local-api-conn").start()
        }
    }

    private fun handle(c: Socket) {
        c.soTimeout = 5000
        val r = c.getInputStream().bufferedReader()
        val first = r.readLine() ?: return
        val parts = first.split(' ')
        if (parts.size < 2) return
        var auth = ""
        var len = 0
        while (true) {
            val line = r.readLine() ?: break
            if (line.isEmpty()) break
            val k = line.substringBefore(':').trim().lowercase()
            val v = line.substringAfter(':', "").trim()
            if (k == "authorization") auth = v
            if (k == "content-length") len = v.toIntOrNull() ?: 0
        }
        if (len in 1..65536) { val buf = CharArray(len); var got = 0; while (got < len) { val n = r.read(buf, got, len - got); if (n < 0) break; got += n } }

        val method = parts[0]
        val path = parts[1].substringBefore('?')
        val query = parts[1].substringAfter('?', "").split('&').filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        fun reply(code: Int, body: JSONObject) {
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            val text = when (code) { 200 -> "OK"; 401 -> "Unauthorized"; 404 -> "Not Found"; 409 -> "Conflict"; else -> "Error" }
            c.getOutputStream().apply {
                write("HTTP/1.1 $code $text\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                write(bytes); flush()
            }
        }
        if (auth != "Bearer $token") { reply(401, JSONObject().put("error", "unauthorized")); return }
        when {
            method == "GET" && path == "/status" -> reply(200, status())
            method == "POST" && path == "/update" -> {
                AppLog.i("Erweiterung: Update von Home Assistant angefordert")
                reply(200, JSONObject().put("ok", true))
                Thread({ onUpdate() }, "ha-update-req").start()
            }
            method == "POST" && path == "/app/update" -> {
                AppLog.i("Erweiterung: App-Update von Home Assistant angefordert")
                if (!AppUpdater.check(ctx)) { reply(409, JSONObject().put("error", AppUpdater.lastError ?: "no_update")); return }
                reply(200, JSONObject().put("ok", true))
                AppUpdater.downloadAndInstall(ctx)
            }
            method == "POST" && path == "/check" -> { checkNow(); reply(200, status()) }
            // ---- Timer (von HA) und Wecker
            method == "POST" && path == "/timer" -> {
                val dec = { k: String -> query[k]?.let { java.net.URLDecoder.decode(it, "UTF-8") }.orEmpty() }
                Clock.timerEvent(ctx, dec("event"), dec("id"), dec("name"), dec("total").toIntOrNull() ?: 0,
                    dec("left").toIntOrNull() ?: 0, query["active"] != "0")
                reply(200, JSONObject().put("ok", true))
            }
            method == "POST" && path == "/timer/sync" -> {
                val arr = org.json.JSONArray(java.net.URLDecoder.decode(query["list"] ?: "[]", "UTF-8"))
                val now = System.currentTimeMillis()
                Clock.timerSync((0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i); val left = o.optInt("left")
                    Clock.Timer(o.getString("id"), o.optString("name"), o.optInt("total"), now + left * 1000L, o.optBoolean("active", true), left)
                })
                reply(200, JSONObject().put("ok", true))
            }
            method == "GET" && path == "/clock" -> reply(200, Clock.status(ctx))
            method == "POST" && path == "/motion" -> {
                Motion.configure(ctx, query["on"]?.let { it == "1" }, query["sens"]?.toIntOrNull(), query["wake"]?.let { it == "1" })
                reply(200, Motion.status(ctx))
            }
            method == "POST" && path == "/clock" -> {
                Clock.configure(ctx, query["sound"], query["ramp"]?.toIntOrNull(), query["volume"]?.toIntOrNull(),
                    query["snooze"]?.toIntOrNull(), query["timer_sound"]?.let { it == "1" }, query["timer_show"]?.let { it == "1" })
                Screen.timersChanged()
                reply(200, Clock.status(ctx))
            }
            method == "POST" && path == "/clock/alarms" -> {
                val arr = org.json.JSONArray(java.net.URLDecoder.decode(query["list"] ?: "[]", "UTF-8"))
                Clock.setAlarms(ctx, (0 until arr.length()).map { Clock.Alarm.from(arr.getJSONObject(it)) })
                reply(200, Clock.status(ctx))
            }
            method == "POST" && path == "/clock/stop" -> { Clock.stop(ctx, snooze = query["snooze"] == "1"); reply(200, Clock.status(ctx)) }
            method == "POST" && path == "/clock/test" -> {
                Clock.ring(ctx, query["kind"] ?: "alarm", "Test", test = true); reply(200, Clock.status(ctx))
            }
            method == "POST" && path == "/timer/cancel" -> {
                Clock.cancelTimer(java.net.URLDecoder.decode(query["id"] ?: "", "UTF-8")); reply(200, JSONObject().put("ok", true))
            }
            method == "POST" && path == "/matter" -> {
                val on = query["on"] == "1"
                reply(200, JSONObject().put("ok", true).put("matter_enabled", on))
                Thread({ onMatter(on) }, "matter-toggle").start()
            }
            method == "POST" && path == "/matter/restart" -> {
                reply(200, JSONObject().put("ok", true))
                onRestartMatter()
            }
            method == "POST" && path == "/zigbee/restart" -> {
                AppLog.i("Erweiterung: Neustart von Zigbee2MQTT angefordert")
                reply(200, JSONObject().put("ok", true))
                Thread({ onRestartZigbee() }, "z2m-restart-req").start()
            }
            // Bildschirm: /screen?on=1&brightness=0-255  bzw. /screen?on=0
            method == "POST" && path == "/screen" -> {
                query["brightness"]?.toIntOrNull()?.let { Screen.setBrightness(ctx, it) }
                when (query["on"]) {
                    "1" -> Screen.turnOn(ctx)
                    "0" -> if (!Screen.turnOff(ctx)) { reply(409, JSONObject().put("error", "screen_admin_missing")); return }
                }
                reply(200, status())
            }
            method == "POST" && path == "/screen/keep_on" -> {
                Screen.setKeepOn(ctx, query["value"] == "1")
                reply(200, status())
            }
            // Standby im Panel: /standby?on=1|0, /standby/config?auto=1&after=5&style=clock|black,
            // /standby/info?l1=…&l2=…&l3=… (Zeilen unter der Uhr, URL-kodiert)
            method == "POST" && path == "/standby" -> {
                Screen.requestStandby(query["on"] == "1")
                Thread.sleep(150) // der Wechsel läuft im UI-Thread; die Antwort soll ihn schon zeigen
                reply(200, status())
            }
            method == "POST" && path == "/standby/config" -> {
                Screen.setStandbyConfig(ctx, query["auto"]?.let { it == "1" }, query["after"]?.toIntOrNull(), query["style"],
                    query["date"]?.let { it == "1" })
                reply(200, status())
            }
            method == "POST" && path == "/standby/info" -> {
                Screen.setStandbyInfo(ctx, listOf("l1", "l2", "l3").mapNotNull { k ->
                    query[k]?.let { java.net.URLDecoder.decode(it, "UTF-8").trim() }?.takeIf { it.isNotEmpty() }
                })
                reply(200, JSONObject().put("ok", true))
            }
            // MQTT im Netzwerk (Seite „HA-Pocket“ in Home Assistant): /mqtt/lan?on=1|0,
            // /mqtt/user?name=…&password=… (anlegen/ändern), /mqtt/user?name=…&delete=1
            // Animation zum Weckwort ohne Ton zeigen (zum Ausprobieren von der Seite „HA-Pocket“ aus)
            method == "POST" && path == "/wakeword/test" -> {
                if (WakeWord.wakeScreen(ctx)) Screen.turnOn(ctx)
                Screen.wakeAnimation()
                reply(200, JSONObject().put("ok", true).put("visible", Screen.inForeground()))
            }
            // Sprachassistent: Die Erweiterung holt über /voice/stream den Ton ab (bleibt offen) und steuert
            // mit /voice/state?s=thinking|idle, /voice/play?url=…&then=listen (antwortet erst nach dem Abspielen)
            // und /voice/listen (zuhören ohne Weckwort).
            method == "GET" && path == "/voice/stream" -> { c.soTimeout = 0; Voice.stream(c.getOutputStream()) }
            method == "POST" && path == "/voice/state" -> {
                when (query["s"]) { "thinking" -> Voice.thinking(); "idle" -> Voice.idle() }
                reply(200, JSONObject().put("ok", true))
            }
            method == "POST" && path == "/voice/play" -> {
                val url = query["url"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }.orEmpty()
                if (url.isEmpty()) { reply(409, JSONObject().put("error", "url fehlt")); return }
                val result = Voice.play(ctx, url, query["then"])
                reply(200, JSONObject().put("played", result == "played").put("superseded", result == "superseded"))
            }
            // Text unter der Animation: /voice/text?heard=…&answer=…; Fehler: /voice/error?text=…&code=…
            method == "POST" && path == "/voice/text" -> {
                Voice.text(query["heard"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }, query["answer"]?.let { java.net.URLDecoder.decode(it, "UTF-8") })
                reply(200, JSONObject().put("ok", true))
            }
            method == "POST" && path == "/voice/error" -> {
                Voice.error(query["text"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }.orEmpty(),
                    query["code"]?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: "Fehler")
                reply(200, JSONObject().put("ok", true))
            }
            method == "POST" && path == "/voice/listen" -> {
                val err = when {
                    !WakeWord.running -> "Das Weckwort ist aus – ohne es ist das Mikrofon nicht offen"
                    !Voice.enabled(ctx) -> "Der Sprachassistent ist ausgeschaltet"
                    !Voice.connected -> "Home Assistant hört noch nicht mit – kurz warten"
                    else -> null
                }
                if (err != null) { reply(409, JSONObject().put("error", err)); return }
                if (WakeWord.wakeScreen(ctx)) Screen.turnOn(ctx)
                if (WakeWord.beepOn(ctx) && query["quiet"] != "1") WakeWord.beep()
                Voice.begin(ctx, "")
                reply(200, JSONObject().put("ok", true))
            }
            // Nur zum Prüfen: Tondatei aus /config statt des Mikrofons (16 kHz, 16 Bit, mono, ohne Kopf)
            method == "POST" && path == "/voice/test" -> {
                val name = query["file"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }.orEmpty()
                val file = java.io.File(paths.config, name)
                val ok = name.isNotEmpty() && ".." !in name && Voice.inject(ctx, file)
                reply(if (ok) 200 else 409, JSONObject().put("ok", ok))
            }
            // Weckwort: /wakeword?on=1|0&model=hey_jarvis&voice=1|0
            method == "POST" && path == "/wakeword" -> {
                query["voice"]?.let { Voice.setEnabled(ctx, it == "1") }
                query["volume"]?.toIntOrNull()?.let { Voice.setVolume(ctx, it) }
                WakeWord.configure(ctx, query["on"]?.let { it == "1" }, query["model"],
                    query["source"]?.toIntOrNull(), query["gain"]?.toFloatOrNull(), query["cutoff"]?.toFloatOrNull(),
                    query["beep"]?.let { it == "1" }, query["wake"]?.let { it == "1" }, query["anim"])
                Thread.sleep(300)
                reply(200, status())
            }
            method == "POST" && path == "/mqtt/lan" -> {
                if (!Zigbee.enabled(paths)) { reply(409, JSONObject().put("error", "Zigbee ist noch nicht eingerichtet")); return }
                Zigbee.setMqttLan(paths, query["on"] == "1")
                reply(200, status())
            }
            method == "POST" && path == "/mqtt/user" -> {
                val dec = { k: String -> query[k]?.let { java.net.URLDecoder.decode(it, "UTF-8") } }
                val err = Zigbee.mqttUser(paths, dec("name")?.trim() ?: "", if (query["delete"] == "1") null else dec("password") ?: "")
                if (err != null) { reply(409, JSONObject().put("error", err)); return }
                reply(200, status())
            }
            else -> reply(404, JSONObject().put("error", "not found"))
        }
    }
}

/** Legt die Home-Assistant-Erweiterung aus der App nach /config/custom_components/hapocket. */
object IntegrationInstaller {
    private const val ASSET_DIR = "hapocket"

    fun install(ctx: Context, paths: Paths) {
        try {
            val target = File(paths.config, "custom_components/hapocket")
            var n = 0
            fun copy(asset: String, dst: File) {
                val children = ctx.assets.list(asset) ?: emptyArray()
                if (children.isEmpty()) {
                    dst.parentFile?.mkdirs()
                    val data = ctx.assets.open(asset).use { it.readBytes() }
                    if (!dst.exists() || !dst.readBytes().contentEquals(data)) { dst.writeBytes(data); n++ }
                } else {
                    dst.mkdirs()
                    for (ch in children) copy("$asset/$ch", File(dst, ch))
                }
            }
            copy(ASSET_DIR, target)
            if (n > 0) AppLog.i("Erweiterung: $n Datei(en) nach /config/custom_components/hapocket gelegt")
        } catch (e: Exception) {
            AppLog.e("Erweiterung konnte nicht angelegt werden", e)
        }
    }
}
