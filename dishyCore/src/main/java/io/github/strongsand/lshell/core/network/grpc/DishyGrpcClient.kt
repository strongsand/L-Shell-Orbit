// =========================================================================
// PROJETO: L-Shell Orbit (L-Shell Orbit Android)
// ARQUIVO: DishyGrpcClient.kt
// PACOTE: io.github.strongsand.lshell.core.network.grpc
// VERSÃO: v1.2 (2026-09-20)
//
// CHANGELOG:
// - [v1.2 | 2026-09-20]: Padronização de imports para 'io.github.strongsand.lshell.*'
//   e 'io.github.strongsand.lshell.proto.*'.
// - [v1.0 | 2026-09-20]: Implementação gRPC OkHttp com endpoint 192.168.100.1:9200.
// =========================================================================

package io.github.strongsand.lshell.core.network.grpc

import io.github.strongsand.lshell.core.model.DishAlerts
import io.github.strongsand.lshell.core.model.DishDeviceInfo
import io.github.strongsand.lshell.core.model.DishObstruction
import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishySnapshot
import io.github.strongsand.lshell.core.model.LatencyStats
import io.github.strongsand.lshell.core.model.ThroughputStats
import io.github.strongsand.lshell.proto.DeviceGrpcKt
import io.github.strongsand.lshell.proto.DishGetStatusRequest
import io.github.strongsand.lshell.proto.DishGetStatusResponse
import io.github.strongsand.lshell.proto.DishGetHistoryRequest
import io.github.strongsand.lshell.proto.DishGetObstructionMapRequest
import io.github.strongsand.lshell.proto.GetDiagnosticsRequest
import io.github.strongsand.lshell.proto.Request
import io.github.strongsand.lshell.proto.RebootRequest
import io.github.strongsand.lshell.proto.DishStowRequest
import io.github.strongsand.lshell.proto.DishInhibitGpsRequest
import io.grpc.ManagedChannel
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.okhttp.OkHttpChannelBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DishyGrpcClient(
    private val host: String = DEFAULT_DISHY_HOST,
    private val port: Int = DEFAULT_DISHY_PORT,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) : Closeable {

    enum class Control { REBOOT, STOW, UNSTOW, INHIBIT_GPS }

    suspend fun control(action: Control): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val request = Request.newBuilder().apply {
                when (action) {
                    Control.REBOOT -> setReboot(RebootRequest.getDefaultInstance())
                    Control.STOW -> setDishStow(DishStowRequest.getDefaultInstance())
                    Control.UNSTOW -> setDishStow(DishStowRequest.newBuilder().setUnstow(true).build())
                    Control.INHIBIT_GPS -> setDishInhibitGps(
                        DishInhibitGpsRequest.newBuilder().setInhibitGps(true).build())
                }
            }.build()
            DeviceGrpcKt.DeviceCoroutineStub(getOrCreateChannel())
                .withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS).handle(request)
            Result.success(Unit)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }

    companion object {
        const val DEFAULT_DISHY_HOST = "192.168.100.1"
        const val DEFAULT_DISHY_PORT = 9200
        const val DEFAULT_TIMEOUT_MS = 3500L
    }

    private val channelRef = AtomicReference<ManagedChannel?>(null)

    data class AlignmentReading(
        val azimuth: Float,
        val desiredAzimuth: Float,
        val elevation: Float,
        val desiredElevation: Float
    )

    data class HistoryReading(
        val current: Long,
        val downloadMbps: List<Float>,
        val uploadMbps: List<Float>,
        val latencyMs: List<Float>,
        val dropPercent: List<Float>,
        /** One-second input-power samples reported by DishGetHistory.power_in, in watts. */
        val powerWatts: List<Float>,
        /** Optional SNR ring; kept separate from the status boolean. */
        val signal: List<Float> = emptyList(),
        /** Internal consumption, independent of the external-input power ring. */
        val consumptionWatts: List<Float> = emptyList(),
        val batteryEvents: List<io.github.strongsand.lshell.core.model.DishBatteryEvent> = emptyList(),
        /** Request to response, from a monotonic clock. Bounds the age of the newest counter. */
        val roundTripMs: Long = 0L
    )

    data class ObstructionMapReading(
        val rows: Int,
        val columns: Int,
        /** Fraction of usable sky per cell. Negative values have not been surveyed yet. */
        val usableFractions: List<Float>,
        val maxThetaDegrees: Float?,
        val referenceFrame: ReferenceFrame
    ) {
        enum class ReferenceFrame { UNKNOWN, EARTH, USER_TERMINAL }
    }

    // Parallel first requests must share one channel; a second one would never be closed.
    @Synchronized
    private fun getOrCreateChannel(): ManagedChannel {
        channelRef.get()?.let { existing ->
            if (!existing.isShutdown && !existing.isTerminated) {
                return existing
            }
        }
        val newChannel = OkHttpChannelBuilder.forAddress(host, port)
            .usePlaintext()
            .keepAliveTime(30, TimeUnit.SECONDS)
            .keepAliveTimeout(5, TimeUnit.SECONDS)
            .build()
        channelRef.set(newChannel)
        return newChannel
    }

    suspend fun fetchStatus(): Result<DishySnapshot> = withContext(Dispatchers.IO) {
        try {
            val channel = getOrCreateChannel()
            val stub = DeviceGrpcKt.DeviceCoroutineStub(channel)
                .withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS)

            val request = Request.newBuilder()
                .setGetStatus(DishGetStatusRequest.getDefaultInstance())
                .build()

            val response = stub.handle(request)

            if (!response.hasDishGetStatus()) {
                return@withContext Result.failure(
                    IllegalStateException("A resposta da Dishy não contém o payload 'dish_get_status'.")
                )
            }

            val statusProto = response.dishGetStatus
            val snapshot = DishyTelemetryMapper.map(statusProto)
            Result.success(snapshot)
        } catch (e: StatusRuntimeException) {
            Result.failure(Exception("Erro gRPC Dishy [${e.status.code}]: ${e.status.description ?: e.message}", e))
        } catch (e: StatusException) {
            Result.failure(Exception("Erro gRPC Dishy [${e.status.code}]: ${e.status.description ?: e.message}", e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(Exception("Falha de conexão com a Starlink em $host:$port: ${e.message}", e))
        }
    }

    suspend fun fetchAlignment(): Result<AlignmentReading> = withContext(Dispatchers.IO) {
        try {
            val response = DeviceGrpcKt.DeviceCoroutineStub(getOrCreateChannel())
                .withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS)
                .handle(Request.newBuilder().setGetDiagnostics(GetDiagnosticsRequest.getDefaultInstance()).build())
            check(response.hasDishGetDiagnostics() && response.dishGetDiagnostics.hasAlignmentStats()) {
                "Esta antena não forneceu os dados de alinhamento."
            }
            val stats = response.dishGetDiagnostics.alignmentStats
            check(listOf(stats.boresightAzimuthDeg, stats.desiredBoresightAzimuthDeg,
                stats.boresightElevationDeg, stats.desiredBoresightElevationDeg).all { it.isFinite() }) {
                "A antena retornou ângulos inválidos."
            }
            Result.success(AlignmentReading(stats.boresightAzimuthDeg, stats.desiredBoresightAzimuthDeg,
                stats.boresightElevationDeg, stats.desiredBoresightElevationDeg))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Explicit technical refresh only; shares the local channel and does not add polling. */
    suspend fun fetchTechnicalStatus(): Result<io.github.strongsand.lshell.proto.DishGetStatusResponse> = withContext(Dispatchers.IO) {
        try {
            val response = DeviceGrpcKt.DeviceCoroutineStub(getOrCreateChannel())
                .withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS)
                .handle(Request.newBuilder().setGetStatus(DishGetStatusRequest.getDefaultInstance()).build())
            check(response.hasDishGetStatus()) { "Missing DishGetStatus response" }
            val status = response.dishGetStatus
            check(status.hasDeviceInfo() || status.hasDeviceState()) { "Empty status" }
            Result.success(status)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }

    suspend fun fetchHistory(): Result<HistoryReading> = withContext(Dispatchers.IO) {
        try {
            val requestedAt = System.nanoTime()
            val response = DeviceGrpcKt.DeviceCoroutineStub(getOrCreateChannel())
                .withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS)
                .handle(Request.newBuilder().setGetHistory(DishGetHistoryRequest.getDefaultInstance()).build())
            val roundTripMs = (System.nanoTime() - requestedAt) / 1_000_000L
            check(response.hasDishGetHistory()) { "A antena não retornou o histórico." }
            val history = response.dishGetHistory
            Result.success(HistoryReading(
                current = history.current,
                downloadMbps = history.downlinkThroughputBpsList.map { it / 1_000_000f },
                uploadMbps = history.uplinkThroughputBpsList.map { it / 1_000_000f },
                latencyMs = history.popPingLatencyMsList,
                dropPercent = history.popPingDropRateList.map { it * 100f },
                powerWatts = history.powerInList,
                signal = history.snrList,
                consumptionWatts = history.powerConsumptionWList,
                batteryEvents = DishyTelemetryMapper.batteryEvents(history, System.currentTimeMillis()),
                roundTripMs = roundTripMs
            ))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }

    suspend fun fetchObstructionMap(): Result<ObstructionMapReading> = withContext(Dispatchers.IO) {
        try {
            val response = DeviceGrpcKt.DeviceCoroutineStub(getOrCreateChannel())
                .withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS)
                .handle(Request.newBuilder()
                    .setDishGetObstructionMap(DishGetObstructionMapRequest.getDefaultInstance())
                    .build())
            check(response.hasDishGetObstructionMap()) { "A antena não retornou o mapa de obstrução." }
            val map = response.dishGetObstructionMap
            val rows = map.numRows.toInt()
            val columns = map.numCols.toInt()
            val expectedCells = rows.toLong() * columns.toLong()
            check(rows > 0 && columns > 0 && expectedCells <= 262_144L) {
                "A antena retornou dimensões inválidas para o mapa."
            }
            check(map.snrCount.toLong() >= expectedCells) {
                "O mapa de obstrução chegou incompleto."
            }
            val frame = when (map.mapReferenceFrameValue) {
                1 -> ObstructionMapReading.ReferenceFrame.EARTH
                2 -> ObstructionMapReading.ReferenceFrame.USER_TERMINAL
                else -> ObstructionMapReading.ReferenceFrame.UNKNOWN
            }
            Result.success(ObstructionMapReading(
                rows = rows,
                columns = columns,
                usableFractions = map.snrList.take(expectedCells.toInt()).map {
                    if (it.isFinite()) it else -1f
                },
                maxThetaDegrees = map.maxThetaDeg.takeIf { it.isFinite() && it > 0f },
                referenceFrame = frame
            ))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }

    /**
     * The next request opens a new connection instead of waiting out gRPC's own retry delay, which
     * grows to two minutes after repeated failures. Requests already running are not interrupted.
     */
    @Synchronized
    fun reconnect() { channelRef.getAndSet(null)?.shutdown() }

    @Synchronized
    override fun close() {
        // close() is also called from Compose disposal and Activity.onDestroy on the main
        // thread. Cancel in-flight calls immediately instead of blocking that thread.
        channelRef.getAndSet(null)?.shutdownNow()
    }
}

