// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import android.content.Context
import app.wayout.proxy.ProxyCandidate
import app.wayout.proxy.ProxyProtocol
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Berim items 10, 20 and 21: test the user's own configs
 * (singles and subscription caches) by TCP ping and by real
 * data exchange, then hand the conclusively dead ones to
 * [Subscriptions.removeConfigs] for deletion. The UI blocks
 * the test while the tunnel is up, so in practice a run
 * happens disconnected, on the device's plain network.
 *
 * Two data-exchange roads, chosen per config by whether the
 * Aether entry is running when its measure starts:
 * - Entry live: the app's own candidate check,
 *   [CoreManager.measureCandidateDelay], the candidate
 *   outbound chained behind the entry and measured natively
 *   against the delay test URL, so real traffic crosses the
 *   exact chain a connection would use and the config's
 *   server is never dialed direct. If the entry dies mid-run,
 *   failures from that point judge the road, not the config:
 *   the result is [Verdict.INCONCLUSIVE] with
 *   [Reason.NO_ENTRY], never dead.
 * - Entry down: [CoreManager.measureCandidateDelayDirect],
 *   the same native measure with the outbound unchained (no
 *   dialerProxy, no Aether outbound), so real traffic crosses
 *   the config itself on the plain network and the verdict is
 *   honest while disconnected. Privacy: the config's server
 *   and the local network see a direct connection from the
 *   device. The only credential sent is the config's own, to
 *   its own server, as any use of the config sends; the only
 *   payload is the delay-test request through it. No extra
 *   credential or payload is added.
 *
 * TCP ping roads, chosen in [Options.tcpRoad]:
 * - [TcpRoad.VIA_ENTRY] (default): prefer the entry, a SOCKS5
 *   CONNECT through it to the config's server and port,
 *   measuring the chain leg a connection really uses and
 *   exposing nothing to the server or the local network.
 *   While the entry is down it falls back to the direct ping
 *   below, the same direct road the data test then takes, so
 *   a disconnected run still reports a real ping.
 * - [TcpRoad.DIRECT]: always a bare TCP connect from the
 *   device to the server, the v2rayNG tcping shape, even
 *   while the entry is live. The server sees the device's
 *   address and the local network sees a connection to that
 *   endpoint; no credential or payload is sent. While the VPN
 *   is up the app's own sockets may ride the tunnel instead,
 *   so a direct reading taken connected may not be direct.
 * - [TcpRoad.OFF]: no ping, data test only. The data road
 *   above still follows the entry state.
 * Hysteria2 is UDP: no TCP ping is attempted for it; its
 * data test runs on either road like any other config.
 *
 * A failed ping alone never condemns a config. [Verdict.DEAD]
 * requires the data test itself to run and fail conclusively
 * (a native no-reply, never a not-tested), twice when
 * [Options.dataConfirmRetry] stands, on whichever road the
 * run took, with the entry alive throughout a chained run.
 * Data success is [Verdict.ALIVE] whatever the ping said.
 * Everything else is inconclusive and stays stored.
 *
 * [test] blocks on the network and on native measures (up to
 * CoreManager's measure budget per config); call it off the
 * main thread. Results carry the raw link as identity for
 * deletion; like Subscriptions.ConfigEntry they are plain
 * classes so no generated toString can print it, and nothing
 * here logs a raw, a server or a name, counts only.
 */
object ConfigTester {

    enum class TcpRoad { OFF, VIA_ENTRY, DIRECT }

    enum class Verdict { ALIVE, DEAD, INCONCLUSIVE }

    enum class Reason {
        /** Real traffic crossed the config; dataDelayMs stands. */
        DATA_OK,

        /** The data test ran, chained or direct, and failed. */
        DATA_FAILED,

        /** The entry died mid-run, so the chain test stopped judging. */
        NO_ENTRY,

        /** The data test was not run or returned not-tested. */
        NOT_TESTED,

        /** Ping answered but no data verdict; not proof of life. */
        TCP_OK_ONLY,

        /** Ping failed and no data verdict; never proof of death. */
        TCP_FAILED_ONLY,

        /** The run was cancelled before this config was judged. */
        CANCELLED,
    }

    class Options(
        /** VIA_ENTRY prefers the entry and falls back to direct while it is down. */
        val tcpRoad: TcpRoad = TcpRoad.VIA_ENTRY,
        val dataTest: Boolean = true,
        val tcpTimeoutMs: Int = 3_000,
        /** A first data failure is measured once more before DEAD. */
        val dataConfirmRetry: Boolean = true,
        val concurrency: Int = 8,
    )

    /** Cooperative cancellation for one [test] run. */
    class CancelToken {
        private val flag = AtomicBoolean(false)
        val cancelled: Boolean get() = flag.get()
        fun cancel() = flag.set(true)
    }

    /**
     * One config's test outcome. [raw] is the deletion
     * identity, never displayed and never logged. A null
     * [tcpPingMs] with [tcpAttempted] false means no ping
     * ran (road off or UDP protocol); with [tcpAttempted]
     * true it means the connect failed. [dataDelayMs] stands
     * only on a passed data test.
     */
    class Result(
        val entryId: String,
        val raw: String,
        val name: String,
        val detail: String,
        val protocol: ProxyProtocol,
        val tcpPingMs: Long?,
        val tcpAttempted: Boolean,
        val dataDelayMs: Long?,
        val verdict: Verdict,
        val reason: Reason,
    ) {
        /** True only when deletion may take this config. */
        val conclusivelyDead: Boolean get() = verdict == Verdict.DEAD

        /** The ping to show and sort by: TCP ping, else the data delay. */
        val pingMs: Long? get() = tcpPingMs ?: dataDelayMs
    }

    /**
     * Pure display order for test results: lowest ping first
     * ([Result.pingMs], the TCP ping or, when no ping stands,
     * the data delay), results with no ping last. The sort is
     * stable, so equal pings and the no-ping tail keep their
     * stored order. The input list is not mutated.
     */
    fun sortByPing(results: List<Result>): List<Result> =
        results.sortedWith(
            compareBy<Result> { it.pingMs == null }
                .thenBy { it.pingMs ?: Long.MAX_VALUE },
        )

    /**
     * Test user configs and return one [Result] per config
     * per entry holding it, in stored order. [entryId] tests
     * exactly that entry, even while disabled; without it
     * every entry is tested, disabled ones only when
     * [includeDisabled]. The same raw in several entries is
     * measured once and reported for each. [onProgress]
     * fires on worker threads as results land, with the
     * running done count and the total.
     */
    fun test(
        context: Context,
        entryId: String? = null,
        includeDisabled: Boolean = false,
        options: Options = Options(),
        cancel: CancelToken? = null,
        onProgress: ((done: Int, total: Int, result: Result) -> Unit)? = null,
    ): List<Result> {
        val targets = Subscriptions.userConfigTargets(context, entryId, includeDisabled)
        if (targets.isEmpty()) return emptyList()
        val batch = "cfgtest-" + UUID.randomUUID().toString()
        // Distinct raws measured once; results expand back to
        // every entry holding the raw.
        val byRaw = LinkedHashMap<String, MutableList<Subscriptions.UserConfigTarget>>()
        for (target in targets) {
            byRaw.getOrPut(target.candidate.raw) { ArrayList() }.add(target)
        }
        val measured = HashMap<String, Measurement>()
        val done = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(options.concurrency.coerceIn(1, 16))
        val runDone = AtomicBoolean(false)
        if (cancel != null) {
            // A native measure can block for its whole budget;
            // cancelling the batch ends it now instead of at
            // the budget. Workers then read the token and
            // judge nothing dead on a cancelled reply.
            val watcher = Thread({
                while (!runDone.get()) {
                    if (cancel.cancelled) {
                        CoreManager.cancelCandidateDelays(batch, "config test cancelled")
                        break
                    }
                    runCatching { Thread.sleep(200) }
                }
            }, "wayout-config-test-cancel")
            watcher.isDaemon = true
            runCatching { watcher.start() }
        }
        try {
            val futures = byRaw.values.map { group ->
                pool.submit<Measurement> {
                    val measurement = measureOne(group[0].candidate, options, batch, cancel)
                    synchronized(measured) { measured[group[0].candidate.raw] = measurement }
                    if (onProgress != null) {
                        for (target in group) {
                            onProgress(
                                done.incrementAndGet(), targets.size,
                                resultOf(target, measurement),
                            )
                        }
                    }
                    measurement
                }
            }
            for (future in futures) {
                runCatching { future.get() }
            }
        } finally {
            runDone.set(true)
            pool.shutdownNow()
        }
        val results = targets.map { target ->
            val measurement = synchronized(measured) { measured[target.candidate.raw] }
                ?: Measurement(null, false, null, Verdict.INCONCLUSIVE, Reason.CANCELLED)
            resultOf(target, measurement)
        }
        LivingLog.log(
            "SUB", "user configs tested",
            mapOf(
                "total" to results.size.toString(),
                "alive" to results.count { it.verdict == Verdict.ALIVE }.toString(),
                "dead" to results.count { it.verdict == Verdict.DEAD }.toString(),
                "inconclusive" to
                    results.count { it.verdict == Verdict.INCONCLUSIVE }.toString(),
                "tcpRoad" to options.tcpRoad.name,
                "dataTest" to options.dataTest.toString(),
            ),
        )
        return results
    }

    /**
     * The deletion map for [Subscriptions.removeConfigs]:
     * only conclusively dead results, grouped by entry.
     * Inconclusive and alive configs never stand here.
     */
    fun deadRemovals(results: List<Result>): Map<String, Set<String>> {
        val removals = LinkedHashMap<String, MutableSet<String>>()
        for (result in results) {
            if (!result.conclusivelyDead) continue
            removals.getOrPut(result.entryId) { LinkedHashSet() }.add(result.raw)
        }
        return removals
    }

    /** Delete every conclusively dead config in [results], one persisted write. */
    fun removeDead(
        context: Context,
        results: List<Result>,
    ): Subscriptions.RemoveConfigsResult =
        Subscriptions.removeConfigs(context, deadRemovals(results))

    // ------------------------------------------------------------ measuring

    private class Measurement(
        val tcpPingMs: Long?,
        val tcpAttempted: Boolean,
        val dataDelayMs: Long?,
        val verdict: Verdict,
        val reason: Reason,
    )

    private fun resultOf(
        target: Subscriptions.UserConfigTarget,
        measurement: Measurement,
    ): Result {
        val row = Subscriptions.configRows(listOf(target.candidate.raw)).firstOrNull()
        return Result(
            entryId = target.entryId,
            raw = target.candidate.raw,
            name = row?.name ?: target.candidate.protocol.name,
            detail = row?.detail ?: target.candidate.protocol.name,
            protocol = target.candidate.protocol,
            tcpPingMs = measurement.tcpPingMs,
            tcpAttempted = measurement.tcpAttempted,
            dataDelayMs = measurement.dataDelayMs,
            verdict = measurement.verdict,
            reason = measurement.reason,
        )
    }

    private fun measureOne(
        candidate: ProxyCandidate,
        options: Options,
        batch: String,
        cancel: CancelToken?,
    ): Measurement {
        if (cancel?.cancelled == true) {
            return Measurement(null, false, null, Verdict.INCONCLUSIVE, Reason.CANCELLED)
        }
        // One road per config, read once: entry live means the
        // chained test, entry down the direct test on the plain
        // network, ping and data alike. A chained run whose
        // entry dies mid-measure stops judging (NO_ENTRY below)
        // instead of silently switching roads halfway.
        val entryLive = AetherSupervisor.isRunning()
        val timeoutMs = options.tcpTimeoutMs.coerceIn(200, 15_000)
        var tcpPingMs: Long? = null
        var tcpAttempted = false
        if (options.tcpRoad != TcpRoad.OFF &&
            candidate.protocol != ProxyProtocol.HYSTERIA2
        ) {
            tcpAttempted = true
            tcpPingMs = if (options.tcpRoad == TcpRoad.VIA_ENTRY && entryLive) {
                tcpPingViaEntry(candidate.server, candidate.port, timeoutMs)
            } else {
                // DIRECT always, VIA_ENTRY as the disconnected
                // fallback: a bare connect, nothing sent.
                tcpPingDirect(candidate.server, candidate.port, timeoutMs)
            }
        }

        var dataDelayMs: Long? = null
        var dataFailures = 0
        var dataNotTested = false
        var noEntry = false
        if (options.dataTest) {
            val attempts = if (options.dataConfirmRetry) 2 else 1
            for (attempt in 1..attempts) {
                if (cancel?.cancelled == true) break
                if (entryLive && !AetherSupervisor.isRunning()) {
                    // The entry died mid-run: failures from
                    // here on judge the road, not the config.
                    noEntry = true
                    dataFailures = 0
                    break
                }
                val delay = if (entryLive) {
                    CoreManager.measureCandidateDelay(candidate, batch)
                } else {
                    CoreManager.measureCandidateDelayDirect(candidate, batch)
                }
                when {
                    cancel?.cancelled == true -> {
                        CoreManager.cancelCandidateDelays(batch, "config test cancelled")
                        return Measurement(
                            tcpPingMs, tcpAttempted, null,
                            Verdict.INCONCLUSIVE, Reason.CANCELLED,
                        )
                    }
                    delay >= 0 -> {
                        dataDelayMs = delay
                        break
                    }
                    delay == -1L -> {
                        if (entryLive && !AetherSupervisor.isRunning()) {
                            noEntry = true
                            dataFailures = 0
                            break
                        }
                        // Ran and no reply landed, on either
                        // road: a conclusive failure, confirmed
                        // by the retry before it can read DEAD.
                        dataFailures++
                    }
                    // -3 and anything else: never tested,
                    // never a dead verdict.
                    else -> {
                        dataNotTested = true
                        break
                    }
                }
            }
        }
        val (verdict, reason) = verdictOf(
            tcpPingMs = tcpPingMs,
            tcpAttempted = tcpAttempted,
            dataDelayMs = dataDelayMs,
            dataFailures = dataFailures,
            dataFailuresNeeded = if (options.dataConfirmRetry) 2 else 1,
            dataNotTested = dataNotTested,
            noEntry = noEntry,
            cancelled = cancel?.cancelled == true,
        )
        return Measurement(tcpPingMs, tcpAttempted, dataDelayMs, verdict, reason)
    }

    /**
     * Pure verdict arithmetic, unit-tested. Data success is
     * life whatever the ping said; death needs the full
     * count of conclusive data failures and nothing
     * inconclusive beside them; a ping alone, passed or
     * failed, is only ever inconclusive.
     */
    internal fun verdictOf(
        tcpPingMs: Long?,
        tcpAttempted: Boolean,
        dataDelayMs: Long?,
        dataFailures: Int,
        dataFailuresNeeded: Int,
        dataNotTested: Boolean,
        noEntry: Boolean,
        cancelled: Boolean,
    ): Pair<Verdict, Reason> = when {
        cancelled -> Verdict.INCONCLUSIVE to Reason.CANCELLED
        dataDelayMs != null -> Verdict.ALIVE to Reason.DATA_OK
        dataFailures >= dataFailuresNeeded.coerceAtLeast(1) &&
            !dataNotTested && !noEntry ->
            Verdict.DEAD to Reason.DATA_FAILED
        noEntry -> Verdict.INCONCLUSIVE to Reason.NO_ENTRY
        dataFailures > 0 || dataNotTested ->
            Verdict.INCONCLUSIVE to Reason.NOT_TESTED
        tcpAttempted && tcpPingMs != null ->
            Verdict.INCONCLUSIVE to Reason.TCP_OK_ONLY
        tcpAttempted -> Verdict.INCONCLUSIVE to Reason.TCP_FAILED_ONLY
        else -> Verdict.INCONCLUSIVE to Reason.NOT_TESTED
    }

    // ------------------------------------------------------------ TCP ping

    /**
     * Bare TCP connect timing, DNS included. Sends nothing;
     * the server and the local network still see the connect
     * itself. This is the disconnected road (and the explicit
     * DIRECT road); the class doc carries the privacy note.
     */
    internal fun tcpPingDirect(server: String, port: Int, timeoutMs: Int): Long? {
        val start = System.nanoTime()
        return try {
            for (address in InetAddress.getAllByName(server)) {
                val remaining = timeoutMs - (System.nanoTime() - start) / 1_000_000L
                if (remaining <= 0) break
                try {
                    Socket().use {
                        it.connect(InetSocketAddress(address, port), remaining.toInt())
                    }
                    return (System.nanoTime() - start) / 1_000_000L
                } catch (e: Exception) {
                    // Next address, same overall deadline.
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * TCP connect timing through the Aether entry SOCKS: the
     * greeting and CONNECT reply are the whole exchange, no
     * payload crosses to the config's server.
     */
    internal fun tcpPingViaEntry(server: String, port: Int, timeoutMs: Int): Long? {
        val start = System.nanoTime()
        return try {
            Socket().use { socket ->
                socket.connect(
                    InetSocketAddress("127.0.0.1", AetherSupervisor.PORT), timeoutMs,
                )
                socket.soTimeout = timeoutMs
                val ok = socksConnectHandshake(
                    socket.getInputStream(), socket.getOutputStream(), server, port,
                )
                if (ok) (System.nanoTime() - start) / 1_000_000L else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * SOCKS5 no-auth CONNECT handshake over open streams,
     * pure enough to unit-test in memory. True only on a
     * success reply (REP 0) with its bound address consumed.
     */
    internal fun socksConnectHandshake(
        input: InputStream,
        output: OutputStream,
        server: String,
        port: Int,
    ): Boolean {
        output.write(byteArrayOf(0x05, 0x01, 0x00))
        output.flush()
        val greeting = readFully(input, 2) ?: return false
        if (greeting[0] != 0x05.toByte() || greeting[1] != 0x00.toByte()) return false
        output.write(socksConnectRequest(server, port))
        output.flush()
        val head = readFully(input, 4) ?: return false
        if (head[0] != 0x05.toByte() || head[1] != 0x00.toByte()) return false
        val addressBytes = when (head[3].toInt() and 0xFF) {
            0x01 -> 4
            0x04 -> 16
            0x03 -> {
                val length = readFully(input, 1) ?: return false
                length[0].toInt() and 0xFF
            }
            else -> return false
        }
        return readFully(input, addressBytes + 2) != null
    }

    /** SOCKS5 CONNECT request bytes: domain, IPv4 or IPv6 literal target. */
    internal fun socksConnectRequest(server: String, port: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x05)
        out.write(0x01)
        out.write(0x00)
        val literal = ipLiteralBytes(server)
        when {
            literal != null && literal.size == 4 -> {
                out.write(0x01)
                out.write(literal)
            }
            literal != null && literal.size == 16 -> {
                out.write(0x04)
                out.write(literal)
            }
            else -> {
                val domain = server.toByteArray(Charsets.UTF_8)
                require(domain.isNotEmpty() && domain.size <= 255) { "bad server name" }
                out.write(0x03)
                out.write(domain.size)
                out.write(domain)
            }
        }
        out.write((port shr 8) and 0xFF)
        out.write(port and 0xFF)
        return out.toByteArray()
    }

    /**
     * Address bytes when [server] is an IP literal, null for
     * a hostname. Detection is syntactic: no resolver runs,
     * so a hostname never leaks to DNS on the entry road.
     */
    internal fun ipLiteralBytes(server: String): ByteArray? {
        val host = server.removeSurrounding("[", "]")
        val isV4 = host.count { it == '.' } == 3 &&
            host.all { it.isDigit() || it == '.' }
        val isV6 = host.contains(':')
        if (!isV4 && !isV6) return null
        return runCatching { InetAddress.getByName(host).address }.getOrNull()
    }

    private fun readFully(input: InputStream, count: Int): ByteArray? {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buffer, read, count - read)
            if (n < 0) return null
            read += n
        }
        return buffer
    }
}
