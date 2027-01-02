package ru.forum.adbfastboottool.candidate

import android.app.Application
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors
import ru.forum.adbfastboottool.FastbootGetVarAllParser
import ru.forum.adbfastboottool.FastbootPartitionInventory
import ru.forum.adbfastboottool.RetainedOperationEventJournal

internal object FixturePort : Probe {
    override fun transportHealthy() = true
    override fun refreshDiagnostics() = "fixture"
    override fun collectInventory(diagnostics: String) = FastbootPartitionInventory.from(
        FastbootGetVarAllParser.parse(listOf(
            "product: $diagnostics", "slot-count: 2", "current-slot: a",
            "has-slot:boot: yes", "partition-size:boot_a: 0x4000000",
            "partition-size:boot_b: 0x4000000", "partition-type:boot_a: raw",
            "partition-type:boot_b: raw"
        ))
    )
}

class CandidateApp : Application() {
    internal lateinit var host: ReadHost
        private set
    internal val listeners = mutableSetOf<() -> Unit>()
    override fun onCreate() {
        super.onCreate()
        val main = Handler(Looper.getMainLooper())
        val update = Runnable { listeners.toList().forEach { it() } }
        host = ReadHost(RetainedOperationEventJournal(File(filesDir, "candidate.events")),
            Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor(), FixturePort) {
            // Callbacks read the current state, never a captured Activity or stale result.
            main.removeCallbacks(update)
            main.post(update)
        }
    }
}
