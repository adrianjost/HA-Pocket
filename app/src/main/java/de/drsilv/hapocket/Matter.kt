package de.drsilv.hapocket

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Matter-Server im Handy: der matter.js-basierte „Open Home Foundation Matter Server“ (npm-Paket
 * `matter-server`) läuft neben Home Assistant im selben Linux. Home Assistant verbindet sich mit
 * ws://127.0.0.1:5580/ws (Integration „Matter“ von Hand hinzufügen, Adresse eintragen).
 *
 * Nur Matter über WLAN/LAN. Kein Bluetooth: Geräte werden über die HA-Companion-App angelernt
 * (die macht Bluetooth + WLAN-Zugang über Google Play-Dienste und übergibt das Gerät dann übers
 * Netz an diesen Server). Thread braucht einen fremden Border-Router – nicht Teil davon.
 *
 * Mehrfachsendungen (mDNS, IPv6) brauchen den Multicast-Lock, den [HaService] ohnehin hält.
 * Eingeschaltet über die Datei files/matter-enabled (LocalApi POST /matter?on=1).
 */
class Matter(private val paths: Paths) {

    companion object {
        const val PORT = 5580
        /** Feste Version: ein Update von Hand prüfen, nicht still mitnehmen. */
        const val VERSION = "1.6.1"
        private const val PREFIX = "/opt/matter-server"
        private const val BIN = "$PREFIX/node_modules/matter-server/dist/esm/bin.js"

        private fun marker(p: Paths) = File(p.files, "matter-enabled")
        fun enabled(p: Paths) = marker(p).exists()
        fun setEnabled(p: Paths, on: Boolean) { if (on) marker(p).writeText("1\n") else marker(p).delete() }
        fun installed(p: Paths) = File(p.rootfs, BIN.trimStart('/')).exists() &&
            File(p.rootfs, "usr/bin/node").exists()

        private val isServer = { c: List<String> -> c.firstOrNull()?.contains("node") == true && c.any { "matter-server" in it } }

        /**
         * Name der WLAN-/LAN-Schnittstelle mit IPv6-Link-Local-Adresse (meist wlan0). Matter spricht
         * Geräte über fe80::…%schnittstelle an; ohne Angabe rät matter.js, und auf Handys gibt es
         * viele Schnittstellen (Mobilfunk, VPN, p2p).
         */
        fun primaryInterface(): String? = try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && listOf("wlan", "eth").any { n -> it.name.startsWith(n) } }
                .firstOrNull { nif -> nif.inetAddresses.toList().any { it is java.net.Inet6Address && it.isLinkLocalAddress } }
                ?.name
        } catch (_: Exception) { null }
    }

    private val proot = Proot(paths)
    private val procs = CopyOnWriteArrayList<Process>()
    @Volatile private var stopping = false
    /** Aus, sobald Node die Schnittstelle nicht kennt („Unknown interface“ → Server bricht ab). */
    @Volatile private var useInterface = true
    @Volatile private var unknownInterface = false
    @Volatile var running = false
        private set

    fun start() {
        if (running) return
        running = true
        stopping = false
        Thread({
            try {
                Procs.stop(isServer) // Rest eines früheren Laufs
                // Download bricht im WLAN gern mal ab (06.12. am Gerät: „I/O error“ beim Entpacken von
                // node + „DNS: transient error“ gleichzeitig) → nicht aufgeben, sondern später nochmal
                var attempt = 0
                while (!stopping && !ensureInstalled()) {
                    val pause = (30L shl minOf(attempt++, 4)).coerceAtMost(600)
                    AppLog.i("Matter: neuer Installationsversuch in ${pause}s (Netzwerk? Speicherplatz?)")
                    var waited = 0L
                    while (waited < pause && !stopping) { Thread.sleep(1000); waited++ }
                }
                if (stopping) return@Thread
                File(paths.config, "matter-server").mkdirs()
                loop()
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                AppLog.e("Matter: Fehler im Ablauf", e)
            } finally { running = false }
        }, "matter").start()
    }

    fun stop() {
        if (!running && procs.isEmpty()) return
        stopping = true
        Procs.stop(isServer)
        procs.forEach { try { it.destroy() } catch (_: Exception) {} }
        AppLog.i("Matter: gestoppt")
    }

    fun restart() {
        if (!running || stopping) return
        AppLog.i("Matter: starte Matter-Server neu")
        Thread({ Procs.stop(isServer) }, "matter-restart").start()
    }

    /**
     * Node.js aus Alpine, matter-server per npm nach /opt/matter-server. Nach einem HA-Update ist
     * das Linux neu → wird hier von selbst nachinstalliert; die Daten (Fabric, Geräte) liegen in
     * /config/matter-server und bleiben (und sind im HA-Backup).
     */
    private fun ensureInstalled(): Boolean {
        val versionFile = File(paths.rootfs, "$PREFIX/.version".trimStart('/'))
        val have = installed(paths) && try { versionFile.readText().trim() == VERSION } catch (_: Exception) { false }
        if (have) return true
        AppLog.i("Matter: installiere Node.js und matter-server $VERSION (einmalig, etwa 250 MB) …")
        var code = run("apk", listOf("apk", "add", "--no-cache", "nodejs", "npm"))
        if (code != 0) { AppLog.e("Matter: Installation von Node.js fehlgeschlagen (Code $code)"); return false }
        // --ignore-scripts: keine nativen Bausteine bauen (Bluetooth/USB/Seriell braucht es hier nicht,
        // und es gibt im Image keinen Compiler). Optionale Pakete (@matter/nodejs!) müssen mit.
        AppLog.i("Matter: lade matter-server per npm (180 Pakete, auf dem Handy einige Minuten) …")
        // --loglevel=http: jede geladene Datei steht im Protokoll, sonst sieht es minutenlang wie hängend aus
        code = run("npm", listOf("sh", "-c",
            // IPv4 zuerst: hängt das Handy im WLAN mit halbem IPv6 (DNS liefert AAAA, Weg fehlt), wartet npm
            // sonst ewig (06.12. am Gerät: > 30 min ohne Ausgabe nach „apk OK“). maxsockets klein fürs Handy.
            "export NODE_OPTIONS=--dns-result-order=ipv4first && " +
                "mkdir -p $PREFIX && cd $PREFIX && " +
                "npm install --no-audit --no-fund --ignore-scripts --omit=dev --loglevel=http --progress=false --fetch-timeout=60000 --maxsockets=4 matter-server@$VERSION && " +
                "echo $VERSION > $PREFIX/.version"))
        if (code != 0) { AppLog.e("Matter: Installation von matter-server fehlgeschlagen (Code $code)"); return false }
        AppLog.i("Matter: Installation fertig")
        return true
    }

    private fun command(): List<String> {
        val args = mutableListOf(
            "node", BIN,
            "--storage-path", "/config/matter-server",
            "--port", PORT.toString(),
            // Kein Passwort auf der WebSocket-Schnittstelle → nur vom Handy selbst erreichbar
            "--listen-address", "127.0.0.1",
            "--log-level", "info",
        )
        if (useInterface) primaryInterface()?.let { args += listOf("--primary-interface", it) }
        return args
    }

    private fun loop() {
        var failsInRow = 0
        while (!stopping) {
            val cmd = command()
            AppLog.i("Matter: starte Matter-Server (${cmd.drop(2).joinToString(" ")})")
            val started = System.currentTimeMillis()
            unknownInterface = false
            val code = run("Matter", cmd) { line -> if ("Unknown interface" in line) unknownInterface = true }
            if (stopping) break
            if (unknownInterface && useInterface) {
                // Am x86-Test (06.12.) gesehen: Name, den Node nicht sieht → FATAL beim Start.
                // Dann ohne Angabe; matter.js nimmt selbst alle Schnittstellen.
                AppLog.i("Matter: Node kennt die WLAN-Schnittstelle nicht – nächster Start ohne --primary-interface")
                useInterface = false
                continue
            }
            failsInRow = if (code == 0 || System.currentTimeMillis() - started > 120_000) 0 else failsInRow + 1
            val pause = (10L shl minOf(failsInRow, 5)).coerceAtMost(300)
            AppLog.i("Matter: Matter-Server beendet (Code $code), Neustart in ${pause}s")
            var waited = 0L
            while (waited < pause && !stopping) { Thread.sleep(1000); waited++ }
        }
    }

    private fun run(name: String, inner: List<String>, onLine: (String) -> Unit = {}): Int {
        val pb = ProcessBuilder(proot.command(inner)).redirectErrorStream(true).directory(paths.files)
        pb.environment().putAll(proot.hostEnv())
        val p = pb.start()
        procs.add(p)
        try {
            p.inputStream.bufferedReader().useLines { lines -> for (l in lines) { AppLog.raw("[$name] $l"); onLine(l) } }
            return p.waitFor()
        } finally { procs.remove(p) }
    }
}
