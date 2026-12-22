package com.nozzleitall.companion

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import net.jamesjennison.klippercompanion.DiscoveredPrinter
import net.jamesjennison.klippercompanion.PrinterDiscovery
import net.jamesjennison.klippercompanion.PrinterKind
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Looks for printers on the home network, when the person asks. It asks each address of the phone's own network one
 * plain question that changes nothing (Moonraker's "who are you"), and lists the printers that answer as the kinds this
 * app shows. Nothing is saved by it: what it finds only fills in the form, and adding a printer still makes its own
 * check.
 *
 * It is narrower on purpose than the scanner the printer clients carry, which also sends other makes' own discovery
 * messages. Those are not plain questions, and this app does not show those makes yet.
 */
object HomeScan {
    /**
     * The ports Moonraker answers on: the web port most printers put in front of it, then its own. The web port first,
     * so that a printer that answers on both is listed at its plain address, as its own screen shows it.
     */
    val PORTS = listOf(80, 7125)

    /**
     * The addresses to ask, given the phone's own address and the length of its network's prefix: the 254 neighbours
     * in the phone's /24, never the phone itself. A larger network is still asked only in the phone's own /24, so the
     * number of questions is bounded; a smaller one only in its own range. Null for anything that is not a private
     * home address: this never runs against the open internet.
     */
    fun hostsToAsk(own: String, prefix: Int): List<String>? {
        val parts = own.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return null
        val (a, b) = parts
        val private = a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        if (!private || prefix !in 8..30) return null
        val self = parts[3]
        val span = if (prefix <= 24) 0..255 else { val size = 1 shl (32 - prefix); val start = self / size * size; start until start + size }
        // The first and last address of a range are the network's own and its broadcast address, not a device.
        return (span.first + 1 until span.last).filter { it != self }.map { "$a.$b.${parts[2]}.$it" }
    }

    /** One of the phone's networks, as far as this search needs to know it. */
    data class Candidate(val wifiOrCable: Boolean, val vpn: Boolean, val address: String?, val prefix: Int)

    /**
     * The phone's own address and prefix length on Wi-Fi or a cable, or null when it is on neither (mobile data, no
     * network). A VPN (Tailscale, say) is often the phone's active network, with a tunnel address that is not on the
     * home network at all, so the networks are taken one by one and a VPN is never the answer: the Wi-Fi or cable
     * network underneath it is. Wi-Fi is preferred to a cable only by order; either is the home network.
     */
    fun pickOwn(networks: List<Candidate>): Pair<String, Int>? =
        networks.firstOrNull { it.wifiOrCable && !it.vpn && it.address != null }?.let { it.address!! to it.prefix }

    fun ownNetwork(context: Context): Pair<String, Int>? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val candidates = manager.allNetworks.mapNotNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            val link = manager.getLinkProperties(network)?.linkAddresses?.firstOrNull { it.address is Inet4Address }
            Candidate(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN), link?.address?.hostAddress, link?.prefixLength ?: 0)
        }
        return pickOwn(candidates)
    }

    /** What one host says to Moonraker's "who are you", as a printer, or null when it is not Moonraker. Two reads at most per port. */
    fun ask(http: OkHttpClient, host: String, ports: List<Int> = PORTS, connectMillis: Int = 400): DiscoveredPrinter? {
        for (port in ports) {
            val open = try { Socket().use { it.connect(InetSocketAddress(host, port), connectMillis); true } } catch (_: Exception) { false }
            if (!open) continue
            val base = if (port == 80) "http://$host" else "http://$host:$port"
            val server = get(http, "$base/server/info")?.optJSONObject("result") ?: continue
            if (!server.has("klippy_state") && !server.has("moonraker_version")) continue
            val info = get(http, "$base/printer/info")?.optJSONObject("result")
            // The address is the one this phone asked, never one the answer names. The words the answer supplies are
            // only ever shown: they are cut to a line's length and anything that is not plain text is taken out.
            val version = plain(info?.optString("software_version"), 60)
            val found = PrinterDiscovery.classifyMoonraker(plain(info?.optString("hostname"), 60), plain(info?.optString("app"), 60), version, if (port == 80) host else "$host:$port")
            // One more read for a printer the version text did not place: what it is made of says more than what it is called.
            val objects = if (found.kind == PrinterKind.GENERIC_KLIPPER) get(http, "$base/printer/objects/list")?.optJSONObject("result")?.optJSONArray("objects") else null
            val names = objects?.let { list -> (0 until list.length()).map { list.optString(it) } }.orEmpty()
            return asCosmosCentauriIfItIsOne(asU1IfItIsOne(found, names, version), names)
        }
        return null
    }

    /** The Snapmaker U1's own object in Klipper, which this app's start checks for that printer read. No other printer has it. */
    const val U1_OBJECT = "print_task_config"

    /**
     * A printer the version text placed as plain Klipper is a Snapmaker U1 all the same when it has the U1's own
     * object. A U1 on other firmware than Snapmaker's (PAXX's, as on the Owner's own, version "2.0.0-paxx12-24") has a
     * version text the printer clients' pattern for a U1 does not match, and was listed as plain Klipper.
     */
    fun asU1IfItIsOne(found: DiscoveredPrinter, objects: List<String>, version: String): DiscoveredPrinter =
        if (found.kind == PrinterKind.GENERIC_KLIPPER && found.slicingModel == net.jamesjennison.klippercompanion.SlicingPrinterModel.GENERIC_KLIPPER && U1_OBJECT in objects)
            found.copy(kind = PrinterKind.SNAPMAKER_U1, slicingModel = net.jamesjennison.klippercompanion.SlicingPrinterModel.SNAPMAKER_U1, detail = "Snapmaker U1" + (if (version.isNotBlank()) " ($version)" else ""))
        else found

    /**
     * A Centauri Carbon running COSMOS (the discovery names it by the firmware's own app string) is its own printer kind
     * here, so it is listed and saved as that, not as plain Klipper. An `AFC` object in Klipper's list means a CANVAS is
     * fitted. The classification itself is shared with the older app and left as it is.
     */
    fun asCosmosCentauriIfItIsOne(found: DiscoveredPrinter, objects: List<String> = emptyList()): DiscoveredPrinter {
        if (found.kind != PrinterKind.GENERIC_KLIPPER || found.slicingModel !in COSMOS_MODELS) return found
        val canvas = AFC_OBJECT in objects
        val model = if (canvas) net.jamesjennison.klippercompanion.SlicingPrinterModel.ELEGOO_CENTAURI_CARBON_COSMOS_CANVAS else net.jamesjennison.klippercompanion.SlicingPrinterModel.ELEGOO_CENTAURI_CARBON
        val version = found.detail.substringAfter("(", "").substringBeforeLast(")", "")
        return found.copy(kind = PrinterKind.ELEGOO_COSMOS, slicingModel = model,
            detail = (if (canvas) "Elegoo Centauri Carbon with CANVAS (COSMOS)" else "Elegoo Centauri Carbon (COSMOS)") + (if (version.isNotBlank()) " ($version)" else ""))
    }

    /** Klipper's name for AFC, which drives the Elegoo CANVAS on COSMOS. */
    const val AFC_OBJECT = "AFC"

    private val COSMOS_MODELS = setOf(net.jamesjennison.klippercompanion.SlicingPrinterModel.ELEGOO_CENTAURI_CARBON, net.jamesjennison.klippercompanion.SlicingPrinterModel.ELEGOO_CENTAURI_CARBON_COSMOS_CANVAS)

    /** Text from a device on the network, made safe to show: no control or format characters, no line breaks, bounded. */
    fun plain(text: String?, limit: Int): String = text.orEmpty().filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }.trim().take(limit)

    private fun get(http: OkHttpClient, url: String): JSONObject? = try {
        http.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) null else r.body?.source()?.let { s -> s.request(64 * 1024); JSONObject(s.buffer.clone().readUtf8()) }
        }
    } catch (_: Exception) { null }

    fun client(connectMillis: Int = 400): OkHttpClient = OkHttpClient.Builder().connectTimeout(connectMillis.toLong(), TimeUnit.MILLISECONDS).readTimeout(1500, TimeUnit.MILLISECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()

    /** How long a whole search may take. What has not answered by then is not waited for. */
    const val SEARCH_MILLIS = 15_000L

    /**
     * Asks every host, many at once, and hands on each printer as it is found. Blocking; it ends when all have been
     * asked, when [cancelled] is set, or after [millis], whichever comes first, and hands nothing on after that.
     */
    fun scan(hosts: List<String>, ports: List<Int> = PORTS, cancelled: AtomicBoolean = AtomicBoolean(false), millis: Long = SEARCH_MILLIS, onFound: (DiscoveredPrinter) -> Unit) {
        val http = client(); val pool = Executors.newFixedThreadPool(32); val over = AtomicBoolean(false)
        val stopped = { cancelled.get() || over.get() }
        try {
            for (host in hosts) pool.execute { if (!stopped()) try { ask(http, host, ports)?.let { if (!stopped()) onFound(it) } } catch (_: Exception) { } }
            pool.shutdown()
            val until = System.nanoTime() + millis * 1_000_000
            while (!pool.isTerminated && !cancelled.get() && System.nanoTime() < until) pool.awaitTermination(100, TimeUnit.MILLISECONDS)
        } finally { over.set(true); pool.shutdownNow(); http.dispatcher.cancelAll(); http.connectionPool.evictAll() }
    }

    /** The kind to offer for a found printer, or null for one this app does not show yet. */
    fun offered(found: DiscoveredPrinter): PrinterKind? = found.kind.takeIf { kind -> OFFERED_KINDS.any { it.first == kind } }
}
