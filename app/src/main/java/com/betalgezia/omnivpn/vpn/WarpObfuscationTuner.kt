package com.betalgezia.omnivpn.vpn

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

/** One line in the tuner's rolling log: a candidate and its probe result. */
data class TuneLog(
    val candidate: AwgObfuscation,
    val latencyMs: Int?,
    val detail: String? = null
)

/** UI-facing state of an obfuscation-tuning run. */
sealed interface TuneState {
    data object Idle : TuneState

    data class Running(
        val stage: String,
        val step: Int,
        val total: Int,
        val log: List<TuneLog>,
        val okCount: Int,
        val mask: String? = null
    ) : TuneState

    data class Found(
        val best: AwgObfuscation,
        val latencyMs: Int,
        val okCount: Int,
        val total: Int,
        val exit: WarpExit? = null,
        val alternatives: List<AwgObfuscation> = emptyList()
    ) : TuneState

    data class NotFound(val total: Int) : TuneState
}

/**
 * Steer-style WARP autotuner.
 *
 * Zapret Manager's Steer does not trust one hardcoded WARP endpoint. Its
 * "с проверкой связи" mode walks Cloudflare's published anycast pools,
 * tries the non-default ports when the default one is silent, rotates the
 * I1 decoy mask when even live-looking endpoints fail, and keeps only the
 * combination that carries real traffic through a non-Russian exit
 * (`_st_warp_scan` in ZapretManager_LuCI.sh). This class mirrors that:
 *
 *  - [WarpAutotunePlanner] builds the same kind of pool: current setup,
 *    Cloudflare /24s (`.1` plus random hosts), ports 2408/500/4500/1701/987,
 *    a spread of the extended port list, then the I1 masks from [WarpMasks].
 *  - [NodeHealthChecker.checkWarpBatch] probes a whole stage in one engine run
 *    and does a real HTTPS request through each candidate - not a TCP connect
 *    or a ping. Only live traffic counts.
 *  - Survivors are re-checked after an 18s hold (WARP's "handshake passes,
 *    tunnel dies" DPI failure) and asked for their Cloudflare exit
 *    (`speed.cloudflare.com/meta`). Russian exits are discarded, same as
 *    Steer's `DME SVX LED KJA REN OVB KZN AER VVO` list.
 *  - The fastest surviving non-RU combination wins; the next few are saved
 *    as fallbacks for the UI.
 *
 * The run is manual (the Settings sheet's "Подобрать параметры" button) and
 * requires the VPN to be disconnected, because this app has exactly one
 * sing-box engine (see [SingBoxEngine]) - the same constraint every other
 * probe has.
 */
@Singleton
class WarpObfuscationTuner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val healthChecker: NodeHealthChecker,
    private val store: WarpObfuscationStore
) {
    fun tune(account: WarpAccount, includeIpv6: Boolean): Flow<TuneState> = channelFlow {
        val current = store.load(store.currentNetworkKey()) ?: WarpAccount.DEFAULT_OBFUSCATION
        val stages = WarpAutotunePlanner.plan(
            current = current,
            accountEndpoint = account.endpoint,
            random = Random(System.currentTimeMillis())
        )
        val total = stages.sumOf { it.candidates.size }

        var step = 0
        var reachableCount = 0
        val log = ArrayDeque<TuneLog>()
        var nextId = 1L

        suspend fun publish(stage: String, mask: String?) {
            send(TuneState.Running(stage, step, total, log.toList(), reachableCount, mask))
        }

        suspend fun record(candidate: AwgObfuscation, health: NodeHealth, detail: String? = null): Int? {
            val ms = (health as? NodeHealth.Reachable)?.latencyMs?.toInt()
            step++
            if (ms != null) reachableCount++
            log.addFirst(TuneLog(candidate, ms, detail ?: failureDetail(health)))
            while (log.size > LOG_LINES) log.removeLast()
            return ms
        }

        // Group 0 is the main pool (current profile + addresses + ports): all
        // of it is scanned before anything is verified, so the winner is the
        // fastest of the pool rather than the first one that answers. Every
        // later group is one mask or junk shape; if it produces a verified
        // winner there is no reason to try the rest.
        for ((_, groupStages) in stages.groupBy { it.group }.toSortedMap()) {
            val reachable = mutableListOf<Pair<AwgObfuscation, Int>>()

            for (stage in groupStages) {
                publish(stage.label, stage.mask.label)
                val byId = mutableMapOf<Long, AwgObfuscation>()
                val nodes = stage.candidates.map { candidate ->
                    val id = nextId++
                    byId[id] = candidate
                    account.copy(endpoint = candidate.endpoint ?: account.endpoint)
                        .toNode(includeIpv6 = includeIpv6, obfuscation = candidate)
                        .copy(id = id, name = candidate.endpoint ?: account.endpoint)
                }
                healthChecker.checkWarpBatch(
                    nodes = nodes,
                    timeoutMs = SCAN_TIMEOUT_MS,
                    concurrency = SCAN_CONCURRENCY
                ) { result ->
                    val candidate = byId[result.node.id] ?: return@checkWarpBatch
                    val ms = record(candidate, result.health)
                    if (ms != null) reachable += candidate to ms
                    publish(stage.label, stage.mask.label)
                }
            }

            if (reachable.isEmpty()) continue

            val finalists = WarpAutotunePlanner.finalists(reachable, VERIFY_LIMIT)
            publish(VERIFY_STAGE, null)
            val byId = mutableMapOf<Long, AwgObfuscation>()
            val nodes = finalists.map { (candidate, _) ->
                val id = nextId++
                byId[id] = candidate
                account.copy(endpoint = candidate.endpoint ?: account.endpoint)
                    .toNode(includeIpv6 = includeIpv6, obfuscation = candidate)
                    .copy(id = id, name = candidate.endpoint ?: account.endpoint)
            }
            val verified = mutableListOf<WarpVerifiedCandidate>()

            healthChecker.checkWarpBatch(
                nodes = nodes,
                timeoutMs = VERIFY_TIMEOUT_MS,
                concurrency = VERIFY_LIMIT,
                holdMs = SUSTAIN_HOLD_MS,
                fetchExit = true
            ) { result ->
                val candidate = byId[result.node.id] ?: return@checkWarpBatch
                val ms = (result.health as? NodeHealth.Reachable)?.latencyMs?.toInt()
                step++
                if (ms != null) {
                    val exit = result.exit
                    if (exit?.isRussia == true) {
                        log.addFirst(TuneLog(candidate, ms, "российский узел ${exit.label}"))
                    } else {
                        val saved = candidate.withExit(exit).copy(tunedLatencyMs = ms)
                        verified += WarpVerifiedCandidate(saved, ms, exit)
                        log.addFirst(
                            TuneLog(
                                candidate = saved,
                                latencyMs = ms,
                                detail = exit?.label?.takeIf { it.isNotBlank() } ?: "трафик идёт"
                            )
                        )
                    }
                } else {
                    log.addFirst(TuneLog(candidate, null, failureDetail(result.health)))
                }
                while (log.size > LOG_LINES) log.removeLast()
                publish(VERIFY_STAGE, null)
            }

            val best = WarpAutotunePlanner.best(verified)
            if (best != null) {
                val alternatives = verified
                    .filter { it.obfuscation != best.obfuscation }
                    .sortedBy { it.latencyMs }
                    .map { it.obfuscation }
                    .take(MAX_ALTERNATIVES)
                send(
                    TuneState.Found(
                        best = best.obfuscation,
                        latencyMs = best.latencyMs,
                        okCount = verified.size,
                        total = total,
                        exit = best.exit,
                        alternatives = alternatives
                    )
                )
                return@channelFlow
            }
        }

        send(TuneState.NotFound(total))
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.Default)

    fun apply(obf: AwgObfuscation, alternatives: List<AwgObfuscation> = emptyList()) =
        store.saveCandidates(
            store.currentNetworkKey(),
            (listOf(obf) + alternatives).take(MAX_ALTERNATIVES + 1)
        )

    fun reset() = store.clear()

    private fun failureDetail(health: NodeHealth): String? = when (health) {
        is NodeHealth.Unreachable -> health.reason
        NodeHealth.Unknown -> "нет ответа"
        NodeHealth.Checking -> null
        is NodeHealth.Reachable -> null
    }

    private companion object {
        const val SCAN_TIMEOUT_MS = 5000
        const val VERIFY_TIMEOUT_MS = 8000
        const val SCAN_CONCURRENCY = 8
        // How many fastest survivors get the 18s hold + exit-country check.
        // Steer also full-checks only the best few, not every live point.
        const val VERIFY_LIMIT = 5
        // Same hold as NodeHealthChecker.checkSustained: past WARP's observed
        // "handshake ok, then silent after ~15s" failure.
        const val SUSTAIN_HOLD_MS = 18_000L
        const val MAX_ALTERNATIVES = 3
        const val LOG_LINES = 5
        const val VERIFY_STAGE = "Проверяем трафик и узел выхода"
    }
}
