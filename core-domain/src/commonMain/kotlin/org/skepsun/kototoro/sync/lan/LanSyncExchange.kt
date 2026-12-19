package org.skepsun.kototoro.sync.lan

import kotlinx.coroutines.withTimeout

/**
 * Full library exchange (protocol v3): both sides announce their local file server
 * (host/port/token in a single bounded frame inside the authenticated channel), then both
 * sides exchange reading-progress batches and library batches (favourites/bookmarks) with
 * the same snapshot-before-apply independence as [LanProgressExchange]. Peers must run the
 * same protocol version on both sides; the readiness bytes make mismatches fail closed.
 */
object LanSyncExchange {
    const val VERSION = 3
    private const val EXCHANGE_TIMEOUT_MS = 180_000L
    private val NO_MANIFEST = byteArrayOf(0)

    suspend fun exchange(
        channel: AuthenticatedLanProgressChannel,
        initiator: Boolean,
        manifestProvider: suspend () -> LanFileManifest?,
        onManifest: suspend (LanFileManifest) -> Unit,
        exportProgress: suspend () -> List<ByteArray>,
        applyProgress: suspend (List<ByteArray>) -> Unit,
        exportLibrary: suspend () -> List<ByteArray>,
        applyLibrary: suspend (List<ByteArray>) -> Unit,
    ) = withTimeout(EXCHANGE_TIMEOUT_MS) {
        val ready = byteArrayOf(0x4b, 0x4c, 0x50, 0x44, VERSION.toByte())
        if (initiator) {
            receiveReady(channel, ready)
            channel.send(LanProgressFrame.Batch(ready.copyOf()))
            // exchange manifests (both directions)
            channel.send(LanProgressFrame.Batch(encodeManifestOrEmpty(manifestProvider())))
            receiveManifest(channel, onManifest)
            sendAll(channel, exportProgress())
            applyProgress(receiveAll(channel))
            sendAll(channel, exportLibrary())
            applyLibrary(receiveAll(channel))
        } else {
            channel.send(LanProgressFrame.Batch(ready.copyOf()))
            receiveReady(channel, ready)
            receiveManifest(channel, onManifest)
            channel.send(LanProgressFrame.Batch(encodeManifestOrEmpty(manifestProvider())))
            val incomingProgress = receiveAll(channel)
            val outgoingProgress = exportProgress()
            sendAll(channel, outgoingProgress)
            applyProgress(incomingProgress)
            val incomingLibrary = receiveAll(channel)
            val outgoingLibrary = exportLibrary()
            sendAll(channel, outgoingLibrary)
            applyLibrary(incomingLibrary)
        }
    }

    private fun encodeManifestOrEmpty(manifest: LanFileManifest?): ByteArray =
        manifest?.let(LanLibraryCodec::encodeManifest) ?: NO_MANIFEST.copyOf()

    private suspend fun receiveManifest(
        channel: AuthenticatedLanProgressChannel,
        onManifest: suspend (LanFileManifest) -> Unit,
    ) {
        val frame = channel.receive(1025)
        val payload = (frame as? LanProgressFrame.Batch)?.payload
            ?: error("LAN sync peer sent no file manifest")
        if (!payload.contentEquals(NO_MANIFEST)) {
            onManifest(LanLibraryCodec.decodeManifest(payload))
        }
    }

    private suspend fun receiveReady(channel: AuthenticatedLanProgressChannel, ready: ByteArray) {
        val frame = channel.receive(ready.size)
        check(frame is LanProgressFrame.Batch && frame.payload.contentEquals(ready)) {
            "LAN sync peer did not confirm protocol readiness"
        }
    }

    private suspend fun sendAll(channel: AuthenticatedLanProgressChannel, packets: List<ByteArray>) {
        val limits = TransferLimits()
        for (packet in packets) limits.add(packet)
        for (packet in packets) channel.send(LanProgressFrame.Batch(packet))
        channel.send(LanProgressFrame.End)
    }

    private suspend fun receiveAll(channel: AuthenticatedLanProgressChannel): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        val limits = TransferLimits()
        while (true) {
            when (val frame = channel.receive(limits.maxNextPayloadBytes)) {
                LanProgressFrame.End -> return packets
                is LanProgressFrame.Batch -> {
                    limits.add(frame.payload)
                    packets += frame.payload
                }
            }
        }
    }

    private class TransferLimits {
        private var packets = 0
        private var bytes = 0
        val maxNextPayloadBytes: Int
            get() = if (packets >= LanProgressExchange.MAX_BATCHES) 0 else
                minOf(LanProgressExchange.MAX_TRANSFER_BYTES - bytes, LanProgressCodec.MAX_BYTES)

        fun add(payload: ByteArray) {
            require(payload.size in 1..maxNextPayloadBytes) { "LAN sync transfer exceeds limits" }
            packets++
            bytes += payload.size
        }
    }
}
