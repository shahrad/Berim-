// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import java.net.Inet4Address
import java.security.MessageDigest

/**
 * Per-network exit memory (item 34): on each operator or
 * Wi-Fi, remember which exit country last connected, so the
 * next connect on the same network tries that country
 * first. A soft ordering hint only, never a pool, never a
 * proof requirement: the general candidates stay in the
 * same checked batch behind a capped preferred head (see
 * [composePreferredFirst]), so a remembered country that
 * stopped working costs one batch window, not the connect.
 *
 * Manual selection always wins. [appliesTo] is the rule in
 * one place: memory applies only under Automatic
 * (selectedCountryCode == null). A chosen country, Saved,
 * a subscription, an exact pick and WARP are all non-null
 * selections and the guarded [preferredCountry] overload
 * returns null for every one of them, so no caller can
 * let memory override the user by forgetting a check. The
 * unguarded [preferredCountry] is the raw lookup for
 * display and tests; Engine selection must use the
 * guarded overload. Recording is not gated the same way:
 * a proven exit country is a fact about this network
 * whoever ordered it, and it only ever steers a later
 * Automatic connect.
 *
 * Network identity without a location permission. The
 * manifest declares no fine/coarse location, no
 * ACCESS_WIFI_STATE and no NEARBY_WIFI_DEVICES, and this
 * module asks for none: on modern Android the SSID reads
 * "<unknown ssid>" and the BSSID reads 02:00:00:00:00:00
 * without one of those, so neither is read here at all.
 * What ACCESS_NETWORK_STATE (already declared) honestly
 * gives is the upstream LinkProperties: default gateway,
 * DNS servers, DHCP domains and the IPv4 subnet. The
 * Wi-Fi/Ethernet key is a SHA-256 prefix over those, so
 * no gateway or DNS address is stored or logged raw.
 * The limit is stated plainly: two homes behind the same
 * router defaults (192.168.1.1 gateway and DNS, /24) hash
 * to the same key and share one memory, and a DNS change
 * on the same router mints a new key and misses. That is
 * acceptable for a capped ordering hint and would not be
 * for anything stronger. Cellular identity is exact by
 * comparison: the registered PLMN (networkOperator, e.g.
 * 43211) needs no permission, with the operator name and
 * then the SIM operator as fallbacks. Dual SIM is the
 * known gap: without READ_PHONE_STATE the subscriptions
 * cannot be enumerated, so the default subscription's
 * operator keys the memory even if data rides the other
 * SIM. A network too weak to name (no gateway and no
 * DNS, no operator, an unknown transport) keys to null
 * and is simply not remembered: no memory beats a wrong
 * shared bucket like a bare "wifi".
 *
 * Which network is "the" network mirrors Engine
 * noteNetworkKey: a caller-supplied upstream first, then
 * the active network when it is not a VPN, then the
 * ranked non-VPN internet networks (validated over
 * captive, Wi-Fi/Ethernet over cellular). At record time
 * the active network is our own TUN, so the ranking finds
 * the underlying road; at lookup time, before TUN up, the
 * active network is that same road. The overloads taking
 * an upstream [Network] exist for the day the service
 * publishes its pinned upstream object beside
 * Engine.upstreamCaps; until then the ranking is the same
 * one learned entry memory already keys off.
 *
 * Storage is one small line-format string in its own
 * preferences file: key|country|lastSuccessMs|count per
 * line, newest first, at most [MAX_NETWORKS] networks,
 * entries older than [TTL_MS] pruned on every read and
 * write. The count is the streak of successes for the
 * standing country on that network; it resets when the
 * country changes and a repeat inside
 * [DEDUPE_WINDOW_MS] refreshes the time without counting
 * twice, because one session can reach CONNECTED, fall
 * back to PROVING on a handover and land again. Nothing
 * here throws into the connect road: every Android entry
 * point is runCatching-wrapped and a failure is a memory
 * miss, never a failed connect.
 */
object NetworkMemory {

    /** Networks remembered at once; the oldest falls off. */
    const val MAX_NETWORKS = 20

    /** A memory older than this is forgotten: 30 days. */
    const val TTL_MS = 30L * 24 * 60 * 60 * 1000

    /** Same network and country inside this window counts once. */
    const val DEDUPE_WINDOW_MS = 15L * 60 * 1000

    private const val PREFS = "berim_network_memory"
    private const val KEY_ENTRIES = "entries_v1"
    private const val MAX_COUNT = 1_000_000

    private val lock = Any()

    /** One remembered network: hashed key, last proven exit country, when, and its success streak. */
    data class Entry(
        val key: String,
        val country: String,
        val lastSuccessMs: Long,
        val successCount: Int,
    )

    // ------------------------------------------------------------- pure rules

    /** The manual-selection rule: memory steers Automatic only. */
    fun appliesTo(selectedCountryCode: String?): Boolean =
        selectedCountryCode == null

    /** A two-letter exit country, uppercased, or null for anything else (empty proof included). */
    fun normalizeCountry(code: String?): String? {
        val trimmed = code?.trim()?.uppercase() ?: return null
        return trimmed.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } }
    }

    /** SHA-256 prefix, equality without the material, same shape as Engine hashedNetworkName. */
    fun hashIdentity(material: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }

    /**
     * Cellular key from operator facts, strongest first:
     * registered PLMN, registered operator name, SIM PLMN,
     * SIM operator name. Null when the modem reports none
     * of them. Names are lowercased and whitespace-collapsed
     * so one operator does not split on spelling wobble.
     */
    fun cellularKey(
        networkOperatorCode: String?,
        networkOperatorName: String?,
        simOperatorCode: String?,
        simOperatorName: String?,
    ): String? {
        fun plmn(code: String?): String? =
            code?.trim()?.takeIf { it.length in 5..6 && it.all { c -> c.isDigit() } }
                ?.let { "plmn:$it" }
        fun name(raw: String?): String? =
            raw?.trim()?.lowercase()?.replace(Regex("\\s+"), " ")
                ?.takeIf { it.isNotEmpty() }?.let { "name:$it" }
        val material = plmn(networkOperatorCode) ?: name(networkOperatorName)
            ?: plmn(simOperatorCode) ?: name(simOperatorName) ?: return null
        return "cell:" + hashIdentity(material)
    }

    /**
     * Wi-Fi/Ethernet key from LinkProperties facts. At
     * least a gateway or a DNS server must stand; domains
     * and subnets only sharpen the identity. Lists are
     * canonicalized (trimmed, lowercased, distinct, sorted)
     * so DHCP answer order never splits one network.
     */
    fun wifiKey(
        transport: String,
        gateways: List<String>,
        dnsServers: List<String>,
        domains: List<String>,
        ipv4Subnets: List<String>,
    ): String? {
        if (transport != "wifi" && transport != "eth") return null
        fun canon(values: List<String>): List<String> = values
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct().sorted()
        val gatewayPart = canon(gateways)
        val dnsPart = canon(dnsServers)
        if (gatewayPart.isEmpty() && dnsPart.isEmpty()) return null
        val domainPart = canon(domains.flatMap { it.split(Regex("[\\s,]+")) })
        val subnetPart = canon(ipv4Subnets)
        val material = listOf(
            "gw=" + gatewayPart.joinToString(","),
            "dns=" + dnsPart.joinToString(","),
            "dom=" + domainPart.joinToString(","),
            "sub=" + subnetPart.joinToString(","),
        ).joinToString("|")
        return transport + ":" + hashIdentity(material)
    }

    /** IPv4 network address for a host/prefix, e.g. 192.168.1.37/24 to 192.168.1.0/24; null if unparseable. */
    fun ipv4Subnet(address: String, prefixLength: Int): String? {
        if (prefixLength !in 0..32) return null
        val parts = address.trim().split(".")
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            value = (value shl 8) or octet.toLong()
        }
        val mask = if (prefixLength == 0) 0L else (0xFFFFFFFFL shl (32 - prefixLength)) and 0xFFFFFFFFL
        val network = value and mask
        val dotted = listOf(24, 16, 8, 0).joinToString(".") { shift ->
            ((network shr shift) and 0xFF).toString()
        }
        return "$dotted/$prefixLength"
    }

    /**
     * Fresh entries only, one per key (newest wins), newest
     * first, capped. A future timestamp (clock moved back)
     * is fresh, never expired by a negative age.
     */
    fun prune(entries: List<Entry>, nowMs: Long): List<Entry> =
        entries
            .filter { normalizeCountry(it.country) != null && it.key.isNotBlank() }
            .filter { nowMs - it.lastSuccessMs <= TTL_MS }
            .groupBy { it.key }
            .values.map { same -> same.maxByOrNull { it.lastSuccessMs }!! }
            .sortedWith(compareByDescending<Entry> { it.lastSuccessMs }.thenBy { it.key })
            .take(MAX_NETWORKS)

    /**
     * Entries after one proven success. An invalid country
     * records nothing. Same country inside the dedupe
     * window refreshes the time without inflating the
     * streak; a country change restarts the streak at one.
     */
    fun record(entries: List<Entry>, key: String, countryCode: String, nowMs: Long): List<Entry> {
        val country = normalizeCountry(countryCode) ?: return prune(entries, nowMs)
        if (key.isBlank()) return prune(entries, nowMs)
        val existing = entries.firstOrNull { it.key == key }
        val count = when {
            existing == null -> 1
            existing.country != country -> 1
            nowMs - existing.lastSuccessMs in 0..DEDUPE_WINDOW_MS ->
                existing.successCount.coerceAtLeast(1)
            nowMs < existing.lastSuccessMs -> existing.successCount.coerceAtLeast(1)
            else -> (existing.successCount + 1).coerceAtMost(MAX_COUNT)
        }
        val updated = Entry(
            key = key,
            country = country,
            lastSuccessMs = maxOf(nowMs, existing?.lastSuccessMs ?: nowMs),
            successCount = count,
        )
        return prune(entries.filterNot { it.key == key } + updated, nowMs)
    }

    /** Remembered country for [key], or null when unknown or expired. */
    fun preferred(entries: List<Entry>, key: String?, nowMs: Long): String? {
        if (key.isNullOrBlank()) return null
        return prune(entries, nowMs).firstOrNull { it.key == key }?.country
    }

    /** Line format, one entry per line: key|country|lastSuccessMs|count. */
    fun encode(entries: List<Entry>): String =
        entries.joinToString("\n") { entry ->
            "${entry.key}|${entry.country}|${entry.lastSuccessMs}|${entry.successCount}"
        }

    /** Strict line parse: a torn or foreign line is skipped, never half-trusted. */
    fun decode(raw: String?): List<Entry> {
        if (raw.isNullOrBlank()) return emptyList()
        val keyShape = Regex("^(wifi|cell|eth):[0-9a-f]{16}$")
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.trim().split("|")
            if (parts.size != 4) return@mapNotNull null
            val key = parts[0].takeIf { keyShape.matches(it) } ?: return@mapNotNull null
            val country = normalizeCountry(parts[1]) ?: return@mapNotNull null
            val lastMs = parts[2].toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val count = parts[3].toIntOrNull()?.takeIf { it in 1..MAX_COUNT }
                ?: return@mapNotNull null
            Entry(key, country, lastMs, count)
        }.toList()
    }

    /**
     * Checked-batch order with the remembered country
     * first, capped: at most a third of the batch (16 of
     * the 48 connect cap, roughly the first submission
     * window) is preferred-country candidates, then the
     * general sample, then any preferred overflow filling
     * space the general sample left. The remembered
     * country is tried first without ever owning the whole
     * scan budget, so a country that died on this network
     * cannot starve every other exit out of the batch.
     * Inputs arrive shuffled by the caller; order inside
     * each part is preserved. Duplicates by [rawOf] keep
     * their first, highest place.
     */
    fun <T> composePreferredFirst(
        preferred: List<T>,
        general: List<T>,
        limit: Int,
        rawOf: (T) -> String,
    ): List<T> {
        if (limit <= 0) return emptyList()
        val cap = (limit + 2) / 3
        val seen = HashSet<String>()
        val ordered = ArrayList<T>(minOf(limit, preferred.size + general.size))
        fun offer(candidates: List<T>) {
            for (candidate in candidates) {
                if (ordered.size >= limit) return
                if (seen.add(rawOf(candidate))) ordered.add(candidate)
            }
        }
        offer(preferred.take(cap))
        offer(general)
        offer(preferred.drop(cap))
        return ordered
    }

    // ------------------------------------------------------------- Android side

    /** Key of the network traffic rides now, or null when it cannot be named without a permission. */
    fun networkKey(context: Context): String? = networkKey(context, null)

    /** [networkKey] with the service's pinned upstream, when the caller holds it. */
    fun networkKey(context: Context, upstream: Network?): String? = runCatching {
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching null
        val network = pickNetwork(cm, upstream) ?: return@runCatching null
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching null
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val tm = context.applicationContext
                    .getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                cellularKey(
                    networkOperatorCode = tm?.networkOperator,
                    networkOperatorName = tm?.networkOperatorName,
                    simOperatorCode = tm?.simOperator,
                    simOperatorName = tm?.simOperatorName,
                )
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> {
                val link = cm.getLinkProperties(network) ?: return@runCatching null
                wifiKey(
                    transport = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        "wifi"
                    } else {
                        "eth"
                    },
                    gateways = link.routes
                        .filter { it.isDefaultRoute }
                        .mapNotNull { it.gateway?.hostAddress },
                    dnsServers = link.dnsServers.mapNotNull { it.hostAddress },
                    domains = listOfNotNull(link.domains),
                    ipv4Subnets = link.linkAddresses.mapNotNull { linkAddress ->
                        val address = linkAddress.address
                        if (address is Inet4Address) {
                            ipv4Subnet(address.hostAddress ?: "", linkAddress.prefixLength)
                        } else {
                            null
                        }
                    },
                )
            }
            else -> null
        }
    }.getOrNull()

    /**
     * Upstream choice mirroring Engine noteNetworkKey: the
     * caller's pinned upstream, else the active network
     * when it is not a VPN, else the best ranked non-VPN
     * internet network (validated over captive, Wi-Fi and
     * Ethernet over cellular). Our own TUN is a VPN
     * transport and never keys its own memory.
     */
    private fun pickNetwork(cm: ConnectivityManager, upstream: Network?): Network? {
        fun usable(network: Network?): Boolean {
            if (network == null) return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        if (usable(upstream)) return upstream
        val active = cm.activeNetwork
        if (usable(active)) return active
        return cm.allNetworks
            .mapNotNull { network -> cm.getNetworkCapabilities(network)?.let { network to it } }
            .filter { (_, caps) ->
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
            .maxWithOrNull(
                compareBy<Pair<Network, NetworkCapabilities>> { (_, caps) ->
                    when {
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> 0
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> 3
                        else -> 2
                    }
                }.thenBy { (_, caps) ->
                    when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 3
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                        else -> 0
                    }
                },
            )?.first
    }

    /** All standing memories, fresh and capped, newest first. For display and a future clear control. */
    fun entries(context: Context): List<Entry> = runCatching {
        synchronized(lock) {
            prune(decode(readRaw(context)), System.currentTimeMillis())
        }
    }.getOrDefault(emptyList())

    /**
     * Record one proven connected exit country on the
     * current network. Call only with a trace-proven
     * country (Engine exitCountry), never a config name
     * flag: the name is a label, the proof is the exit.
     * An empty or invalid country and an unnameable
     * network record nothing.
     */
    fun recordSuccess(context: Context, countryCode: String) =
        recordSuccess(context, countryCode, null)

    /** [recordSuccess] with the service's pinned upstream, when the caller holds it. */
    fun recordSuccess(context: Context, countryCode: String, upstream: Network?) {
        val country = normalizeCountry(countryCode) ?: return
        runCatching {
            val key = networkKey(context, upstream) ?: return@runCatching
            synchronized(lock) {
                val nowMs = System.currentTimeMillis()
                val updated = record(decode(readRaw(context)), key, country, nowMs)
                context.applicationContext
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_ENTRIES, encode(updated)).apply()
            }
            LivingLog.log(
                "NET", "network memory recorded",
                mapOf(
                    "country" to country,
                    "net" to LivingLog.pseudonym(key, "network"),
                    "transport" to key.substringBefore(':'),
                ),
            )
        }
    }

    /**
     * Raw remembered country for the current network.
     * Display and tests only: selection must use the
     * guarded overload so a manual choice is never
     * steered by memory.
     */
    fun preferredCountry(context: Context): String? = runCatching {
        val key = networkKey(context) ?: return@runCatching null
        preferred(entries(context), key, System.currentTimeMillis())
    }.getOrNull()

    /**
     * The selection road: remembered country only under
     * Automatic ([selectedCountryCode] == null); any
     * manual pool returns null and memory does not
     * interfere.
     */
    fun preferredCountry(context: Context, selectedCountryCode: String?): String? =
        preferredCountry(context, selectedCountryCode, null)

    /** Guarded [preferredCountry] with the service's pinned upstream, when the caller holds it. */
    fun preferredCountry(
        context: Context,
        selectedCountryCode: String?,
        upstream: Network?,
    ): String? {
        if (!appliesTo(selectedCountryCode)) return null
        return runCatching {
            val key = networkKey(context, upstream) ?: return@runCatching null
            preferred(entries(context), key, System.currentTimeMillis())
        }.getOrNull()
    }

    /** Forget every network. For a future settings control; nothing calls this yet. */
    fun clear(context: Context) {
        runCatching {
            synchronized(lock) {
                context.applicationContext
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().remove(KEY_ENTRIES).apply()
            }
        }
    }

    private fun readRaw(context: Context): String? =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null)
}
