package com.example.gnssguard

import android.location.GnssMeasurement
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.FileWriter
import java.time.Instant
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/** Offline replay of paired snapshot/raw CSV captures through the production detector. */
class GnssOfflineReplayTest {
    @Test
    fun replayAllPairedCsvScenarios() {
        // The recordings show real drives, so they are not in the repository: without them the test is skipped.
        val repositoryRoot = findRepositoryRoot()
        assumeTrue("No GNSS_data folder with recordings", repositoryRoot != null)
        val dataDirectory = File(repositoryRoot, "GNSS_data")
        val snapshotFiles = dataDirectory.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.startsWith(SNAPSHOT_PREFIX) && it.extension == "csv" }
            .sortedBy { it.name }
        val pairs = snapshotFiles.mapNotNull { snapshotFile ->
            val suffix = snapshotFile.name.removePrefix(SNAPSHOT_PREFIX)
            val rawFile = File(dataDirectory, RAW_PREFIX + suffix)
            if (rawFile.isFile) CsvPair(snapshotFile, rawFile, scenarioName(suffix)) else null
        }

        assertTrue("No paired snapshot/raw CSV files found in ${dataDirectory.path}", pairs.isNotEmpty())
        val outputDirectory = File(dataDirectory, OUTPUT_DIRECTORY).apply { mkdirs() }
        val summaries = pairs.map { pair -> replay(pair, outputDirectory) }
        writeSummary(File(outputDirectory, "summary.md"), summaries)

        assertTrue("Replay produced no epochs", summaries.all { it.totalEpochs > 0 })
        println("Offline GNSS replay: ${summaries.size} paired scenarios; outputs: ${outputDirectory.path}")
    }

    private fun replay(pair: CsvPair, outputDirectory: File): ScenarioSummary {
        val snapshots = readCsv(pair.snapshotFile).mapNotNull(::snapshotRow).sortedBy { it.timestampMillis }
        require(snapshots.isNotEmpty()) { "No valid snapshot rows in ${pair.snapshotFile.name}" }
        val rawRows = readCsv(pair.rawFile).mapNotNull(::rawRow)
        val rawBySnapshot = Array(snapshots.size) { mutableListOf<RawRow>() }
        var maximumRawAlignmentOffsetMillis = 0L
        rawRows.forEach { row ->
            val index = nearestSnapshotIndex(snapshots, row.recordedAtMillis)
            maximumRawAlignmentOffsetMillis = maxOf(
                maximumRawAlignmentOffsetMillis,
                abs(row.recordedAtMillis - snapshots[index].timestampMillis)
            )
            rawBySnapshot[index] += row
        }

        val detector = GnssIntegrityDetector()
        val results = mutableListOf<ReplayRow>()
        snapshots.forEachIndexed { index, snapshot ->
            val input = snapshot.toDetectorInput(rawBySnapshot[index])
            results += ReplayRow(
                recordedAt = snapshot.recordedAt,
                scenario = pair.scenario,
                input = input,
                state = detector.update(input)
            )
        }

        writeEpochOutput(File(outputDirectory, "${pair.scenario}_detector_replay.csv"), results)
        return ScenarioSummary(
            pair.scenario,
            pair.snapshotFile.name,
            pair.rawFile.name,
            results,
            rawRows.size,
            maximumRawAlignmentOffsetMillis
        )
    }

    private fun nearestSnapshotIndex(snapshots: List<SnapshotRow>, recordedAtMillis: Long): Int {
        var low = 0
        var high = snapshots.lastIndex
        while (low <= high) {
            val middle = (low + high) ushr 1
            when {
                snapshots[middle].timestampMillis < recordedAtMillis -> low = middle + 1
                snapshots[middle].timestampMillis > recordedAtMillis -> high = middle - 1
                else -> return middle
            }
        }
        if (low > snapshots.lastIndex) return snapshots.lastIndex
        if (high < 0) return 0
        val beforeDelta = abs(recordedAtMillis - snapshots[high].timestampMillis)
        val afterDelta = abs(snapshots[low].timestampMillis - recordedAtMillis)
        return if (beforeDelta <= afterDelta) high else low
    }

    private fun snapshotRow(fields: Map<String, String>): SnapshotRow? {
        val recordedAt = fields["timestamp"]?.takeIf(String::isNotBlank) ?: return null
        val timestampMillis = parseTimestamp(recordedAt) ?: return null
        return SnapshotRow(
            recordedAt = recordedAt,
            timestampMillis = timestampMillis,
            latitude = fields.doubleOrNull("latitude"),
            longitude = fields.doubleOrNull("longitude"),
            accuracyMeters = fields.floatOrNull("accuracy"),
            reportedSpeedMps = fields.floatOrNull("speed"),
            satellitesVisible = fields.intOrZero("satellitesVisible"),
            satellitesUsedInFix = fields.intOrZero("satellitesUsedInFix"),
            rawMeasurementCount = fields.intOrZero("rawMeasurementCount"),
            averageCn0DbHz = fields.doubleOrNull("averageCn0") ?: Double.NaN,
            averageAgcDb = fields.doubleOrNull("averageAgc")
        )
    }

    private fun rawRow(fields: Map<String, String>): RawRow? {
        val recordedAt = fields["recordedAt"]?.takeIf(String::isNotBlank) ?: return null
        val timestampMillis = parseTimestamp(recordedAt) ?: return null
        val svid = fields.intOrNull("svid") ?: return null
        val constellation = fields.intOrNull("constellationType") ?: return null
        return RawRow(
            recordedAtMillis = timestampMillis,
            svid = svid,
            constellationType = constellation,
            carrierFrequencyHz = fields.doubleOrNull("carrierFrequencyHz")
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.toLong(),
            state = fields.intOrNull("state"),
            receivedSvTimeNanos = fields.longOrNull("receivedSvTimeNanos"),
            fullBiasNanosPresent = fields.longOrNull("fullBiasNanos") != null,
            pseudorangeRateMps = fields.doubleOrNull("pseudorangeRateMetersPerSecond")
        )
    }

    private fun SnapshotRow.toDetectorInput(rawRows: List<RawRow>): DetectorInput {
        val rawFeatures = rawRows.takeIf { it.isNotEmpty() }?.toRawFeatures()
        return DetectorInput(
            timestampMillis = timestampMillis,
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = accuracyMeters,
            reportedSpeedMps = reportedSpeedMps,
            satellitesVisible = satellitesVisible,
            satellitesUsedInFix = satellitesUsedInFix,
            rawMeasurementCount = rawMeasurementCount,
            averageCn0DbHz = averageCn0DbHz,
            averageAgcDb = averageAgcDb,
            rawFeatures = rawFeatures
        )
    }

    private fun List<RawRow>.toRawFeatures(): RawGnssFeatures {
        val signalIds = mapTo(mutableSetOf()) { row ->
            RawSignalId(row.constellationType, row.svid, row.carrierFrequencyHz)
        }
        val latestReceivedSvTimes = mutableMapOf<RawSignalId, Pair<Long, Long>>()
        forEach { row ->
            val receivedTime = row.receivedSvTimeNanos ?: return@forEach
            val key = RawSignalId(row.constellationType, row.svid, row.carrierFrequencyHz)
            val previous = latestReceivedSvTimes[key]
            if (previous == null || row.recordedAtMillis >= previous.first) {
                latestReceivedSvTimes[key] = row.recordedAtMillis to receivedTime
            }
        }
        val validRates = mapNotNull { it.pseudorangeRateMps?.takeIf(Double::isFinite) }
        val meanRate = validRates.takeIf { it.isNotEmpty() }?.average()
        val rateStdDev = meanRate?.let { mean ->
            sqrt(validRates.sumOf { (it - mean) * (it - mean) } / validRates.size)
        }
        val knownCount = count { ((it.state ?: 0) and GnssMeasurement.STATE_TOW_KNOWN) != 0 }
        val decodedCount = count { ((it.state ?: 0) and GnssMeasurement.STATE_TOW_DECODED) != 0 }
        return RawGnssFeatures(
            signalIds = signalIds,
            receivedSvTimeNanosBySignal = latestReceivedSvTimes.mapValues { it.value.second },
            towKnownMeasurementCount = knownCount,
            towDecodedMeasurementCount = decodedCount,
            fullBiasValid = any { it.fullBiasNanosPresent },
            meanPseudorangeRateMps = meanRate,
            pseudorangeRateStdDevMps = rateStdDev
        )
    }

    private fun writeEpochOutput(file: File, rows: List<ReplayRow>) {
        FileWriter(file).buffered().use { writer ->
            writer.appendLine(EPOCH_HEADER)
            rows.forEach { row ->
                val input = row.input
                val state = row.state
                writer.appendCsvRow(
                    row.recordedAt,
                    state.timestampMillis.toString(),
                    row.scenario,
                    state.integrity.name,
                    state.quality.name,
                    state.precursor.name,
                    state.integrityScore.csvNumber(),
                    state.qualityScore.csvNumber(),
                    state.recoveryPhase.name,
                    state.evidence.sortedBy { it.name }.joinToString("+") { it.name },
                    input.latitude.csvNumber(),
                    input.longitude.csvNumber(),
                    input.reportedSpeedMps.csvNumber(),
                    input.satellitesVisible.toString(),
                    input.satellitesUsedInFix.toString(),
                    input.rawMeasurementCount.toString(),
                    input.averageCn0DbHz.csvNumber(),
                    input.averageAgcDb.csvNumber()
                )
            }
        }
    }

    private fun writeSummary(file: File, summaries: List<ScenarioSummary>) {
        FileWriter(file).buffered().use { writer ->
            writer.appendLine("# GNSS Detector v0.7 offline replay")
            writer.appendLine()
            writer.appendLine("Replay uses the production `GnssIntegrityDetector` and its default `DetectorConfig`.")
            writer.appendLine("Snapshot `timestamp` and raw `recordedAt` are parsed as recorded UTC instants. Raw rows are assigned to the nearest snapshot timestamp; no fixed epoch interval is assumed. `measurementClockTimeNanos`/`epochGnssTimeNanos` is not treated as an absolute timestamp.")
            writer.appendLine()
            writer.appendLine("## Summary")
            writer.appendLine()
            writer.appendLine("| Scenario | Epochs | NORMAL % | INTEGRITY ANOMALY % | SPOOF % | UNKNOWN % | GNSS OK % | DEGRADED % | LOST % | Strong/no-fix | First SPOOF | First ANOMALY | First DEGRADED | First LOST | Recovery | Max integrity score |")
            writer.appendLine("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---|---|---|---|---:|")
            summaries.forEach { summary -> writer.appendLine(summary.toMarkdownRow()) }
            writer.appendLine()
            writer.appendLine("## Input pairs")
            writer.appendLine()
            summaries.forEach { summary ->
                writer.appendLine("- `${summary.scenario}`: `${summary.snapshotFile}` + `${summary.rawFile}`; output `${summary.scenario}_detector_replay.csv` (${summary.totalEpochs} epochs, ${summary.rawRowsAssigned} raw rows, max nearest-time offset ${summary.maximumRawAlignmentOffsetMillis} ms).")
            }
            writer.appendLine()
            writer.appendLine("## State transition timeline")
            writer.appendLine()
            summaries.forEach { summary ->
                writer.appendLine("### ${summary.scenario}")
                writer.appendLine()
                val transitions = summary.transitions()
                if (transitions.isEmpty()) {
                    writer.appendLine("No integrity, quality, or recovery-phase transitions.")
                } else {
                    val selected = (transitions.take(TIMELINE_EDGE_COUNT) + transitions.takeLast(TIMELINE_EDGE_COUNT))
                        .distinctBy { it.index }
                    selected.forEach { transition ->
                        writer.appendLine("- `${transition.recordedAt}`: `${transition.from}` → `${transition.to}`; active evidence: `${transition.evidence.ifBlank { "NONE" }}`")
                    }
                    if (transitions.size > selected.size) {
                        writer.appendLine("- … ${transitions.size - selected.size} intermediate transitions omitted; all epochs are in the per-epoch CSV.")
                    }
                }
                writer.appendLine()
            }
            writer.appendLine("## Mapping notes")
            writer.appendLine()
            writer.appendLine("- `timestampMillis` is `Instant.parse(snapshot.timestamp).toEpochMilli()`; snapshot timestamps are the input timeline for detector windows and TTFF.")
            writer.appendLine("- Raw `recordedAt` timestamps are used only to associate raw rows to the nearest snapshot epoch. GNSS clock fields are not mixed with UTC time.")
            writer.appendLine("- Snapshot blank latitude/longitude/accuracy/speed/AGC map to null. Blank average C/N0 maps to `NaN` because the model uses a non-null `Double`; blank integer counts use the model's zero default.")
            writer.appendLine("- An epoch with no associated raw records has `rawFeatures = null`. Raw signal IDs, latest received-SV-time per signal, TOW state counts, full-bias availability, and finite pseudorange-rate aggregates are derived only from available raw CSV columns.")
            writer.appendLine("- Snapshot constellation counts and raw C/N0/AGC rows are not reinterpreted as detector inputs beyond the explicit snapshot fields. No expected scenario label affects replay decisions.")
        }
    }

    private fun ScenarioSummary.toMarkdownRow(): String {
        val integrity = rows.map { it.state.integrity }
        val quality = rows.map { it.state.quality }
        fun percent(values: List<Enum<*>>, target: Enum<*>): String =
            percentage(values.count { it == target }, totalEpochs)
        val recovery = recoveryDescription()
        return "| $scenario | $totalEpochs | ${percent(integrity, IntegrityState.NORMAL)} | ${percent(integrity, IntegrityState.INTEGRITY_ANOMALY)} | ${percent(integrity, IntegrityState.SPOOF_SUSPECTED)} | ${percent(integrity, IntegrityState.UNKNOWN)} | ${percent(quality, GnssQualityState.OK)} | ${percent(quality, GnssQualityState.GNSS_DEGRADED)} | ${percent(quality, GnssQualityState.GNSS_LOST)} | ${rows.count { it.state.precursor == PrecursorState.STRONG_SIGNAL_NO_FIX }} | ${firstTimestamp { it.state.integrity == IntegrityState.SPOOF_SUSPECTED }} | ${firstTimestamp { it.state.integrity == IntegrityState.INTEGRITY_ANOMALY }} | ${firstTimestamp { it.state.quality == GnssQualityState.GNSS_DEGRADED }} | ${firstTimestamp { it.state.quality == GnssQualityState.GNSS_LOST }} | $recovery | ${rows.maxOfOrNull { it.state.integrityScore }?.csvNumber() ?: ""} |"
    }

    private fun ScenarioSummary.firstTimestamp(predicate: (ReplayRow) -> Boolean): String =
        rows.firstOrNull(predicate)?.recordedAt ?: "—"

    private fun ScenarioSummary.recoveryDescription(): String {
        val recoveryRows = rows.filter { it.state.recoveryPhase == RecoveryPhase.RECOVERING }
        if (recoveryRows.isEmpty()) return "not observed"
        val firstRecovering = recoveryRows.first()
        val recoveryStartIndex = rows.indexOf(firstRecovering)
        val recovered = rows.drop(recoveryStartIndex)
            .firstOrNull { it.state.recoveryPhase == RecoveryPhase.NORMAL_OPERATION }
        return if (recovered != null) {
            "${firstRecovering.recordedAt} → NORMAL_OPERATION ${recovered.recordedAt}"
        } else {
            "RECOVERING from ${firstRecovering.recordedAt}; no NORMAL_OPERATION in capture"
        }
    }

    private fun ScenarioSummary.transitions(): List<StateTransition> = rows.mapIndexedNotNull { index, current ->
        if (index == 0) return@mapIndexedNotNull null
        val previous = rows[index - 1]
        val from = previous.state.stateLabel()
        val to = current.state.stateLabel()
        if (from == to) null else StateTransition(
            index = index,
            recordedAt = current.recordedAt,
            from = from,
            to = to,
            evidence = current.state.evidence.sortedBy { it.name }.joinToString("+") { it.name }
        )
    }

    private fun DetectorState.stateLabel() = "${integrity.name}/${quality.name}/${recoveryPhase.name}"

    private fun findRepositoryRoot(): File? {
        var directory = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (true) {
            if (File(directory, "AGENTS.md").isFile && File(directory, "GNSS_data").isDirectory) return directory
            directory = directory.parentFile ?: break
        }
        return null
    }

    private fun readCsv(file: File): List<Map<String, String>> =
        BufferedReader(FileReader(file)).use { reader ->
            val header = reader.readLine()?.let(::parseCsvLine) ?: return@use emptyList()
            generateSequence { reader.readLine() }
                .filter(String::isNotBlank)
                .map(::parseCsvLine)
                .map { values -> header.mapIndexedNotNull { index, name -> values.getOrNull(index)?.let { name to it } }.toMap() }
                .toList()
        }

    private fun parseCsvLine(line: String): List<String> {
        val values = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var index = 0
        while (index < line.length) {
            val char = line[index]
            when {
                char == '"' && quoted && index + 1 < line.length && line[index + 1] == '"' -> {
                    field.append('"')
                    index++
                }
                char == '"' -> quoted = !quoted
                char == ',' && !quoted -> {
                    values += field.toString()
                    field.setLength(0)
                }
                else -> field.append(char)
            }
            index++
        }
        values += field.toString()
        return values
    }

    private fun parseTimestamp(value: String): Long? = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
    private fun Map<String, String>.doubleOrNull(key: String): Double? = get(key)?.toDoubleOrNull()?.takeIf(Double::isFinite)
    private fun Map<String, String>.floatOrNull(key: String): Float? = doubleOrNull(key)?.toFloat()?.takeIf(Float::isFinite)
    private fun Map<String, String>.longOrNull(key: String): Long? = get(key)?.toLongOrNull()
    private fun Map<String, String>.intOrNull(key: String): Int? = get(key)?.toIntOrNull()
    private fun Map<String, String>.intOrZero(key: String): Int = intOrNull(key) ?: 0
    private fun Double?.csvNumber(): String = this?.takeIf(Double::isFinite)?.toString().orEmpty()
    private fun Float?.csvNumber(): String = this?.takeIf(Float::isFinite)?.toString().orEmpty()
    private fun java.io.BufferedWriter.appendCsvRow(vararg values: String) {
        appendLine(values.joinToString(",") { value ->
            if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
                "\"${value.replace("\"", "\"\"")}\""
            } else value
        })
    }

    private fun percentage(count: Int, total: Int): String =
        String.format(Locale.US, "%.2f%%", count * 100.0 / total)

    private data class CsvPair(val snapshotFile: File, val rawFile: File, val scenario: String)
    private data class SnapshotRow(
        val recordedAt: String,
        val timestampMillis: Long,
        val latitude: Double?,
        val longitude: Double?,
        val accuracyMeters: Float?,
        val reportedSpeedMps: Float?,
        val satellitesVisible: Int,
        val satellitesUsedInFix: Int,
        val rawMeasurementCount: Int,
        val averageCn0DbHz: Double,
        val averageAgcDb: Double?
    )
    private data class RawRow(
        val recordedAtMillis: Long,
        val svid: Int,
        val constellationType: Int,
        val carrierFrequencyHz: Long?,
        val state: Int?,
        val receivedSvTimeNanos: Long?,
        val fullBiasNanosPresent: Boolean,
        val pseudorangeRateMps: Double?
    )
    private data class ReplayRow(
        val recordedAt: String,
        val scenario: String,
        val input: DetectorInput,
        val state: DetectorState
    )
    private data class StateTransition(
        val index: Int,
        val recordedAt: String,
        val from: String,
        val to: String,
        val evidence: String
    )
    private data class ScenarioSummary(
        val scenario: String,
        val snapshotFile: String,
        val rawFile: String,
        val rows: List<ReplayRow>,
        val rawRowsAssigned: Int,
        val maximumRawAlignmentOffsetMillis: Long
    ) {
        val totalEpochs: Int get() = rows.size
    }

    companion object {
        private const val SNAPSHOT_PREFIX = "gnss_log_"
        private const val RAW_PREFIX = "gnss_measurements_"
        private const val OUTPUT_DIRECTORY = "replay_output"
        private const val TIMELINE_EDGE_COUNT = 3
        private const val EPOCH_HEADER = "recordedAt,timestampMillis,scenario,integrityState,qualityState,precursorState,integrityScore,qualityScore,recoveryPhase,evidenceTypes,latitude,longitude,reportedSpeedMps,satellitesVisible,satellitesUsedInFix,rawMeasurementCount,averageCn0DbHz,averageAgcDb"

        private fun scenarioName(pairSuffix: String): String =
            pairSuffix.removeSuffix(".csv").replaceFirst(Regex("^\\d{8}_\\d{6}_"), "")
    }
}
