package dev.valnook.data

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.io.PlatformTestStorageRegistry
import dev.valnook.crypto.KdfParams
import dev.valnook.crypto.Passphrase
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * How long one passphrase derivation takes on this device and how much Java heap it needs. A measurement, not a check:
 * runs only with `-e kdfTiming true`. Optional `-e kdfMemoryMib N`, `-e kdfIterations N` and `-e kdfRuns N` try other
 * costs; the defaults are the format's defaults. Results go to the log (tag KdfTiming) and to kdf-timing.json in the
 * test output files.
 */
@OptInTest
@RunWith(AndroidJUnit4::class)
class KdfTimingTest {
    @Test fun measures_passphrase_derivation() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("kdfTiming") == "true")
        val memoryKib = (arguments.getString("kdfMemoryMib")?.toIntOrNull() ?: (KdfParams.DEFAULT_MEMORY_KIB / 1024)) * 1024
        val iterations = arguments.getString("kdfIterations")?.toIntOrNull() ?: KdfParams.DEFAULT_ITERATIONS
        val runs = arguments.getString("kdfRuns")?.toIntOrNull()?.coerceIn(1, 20) ?: 5
        val salt = ByteArray(KdfParams.SALT_SIZE).also(SecureRandom()::nextBytes)
        val params = KdfParams(memoryKib, iterations, 1, salt)
        val passphrase = "Synthetic-Timing-Passphrase".toCharArray()

        val runtime = Runtime.getRuntime()
        System.gc()
        val heapBefore = runtime.totalMemory() - runtime.freeMemory()
        val peakHeap = AtomicLong(heapBefore)
        val sampling = AtomicBoolean(true)
        val sampler = thread(name = "kdf-heap-sampler") {
            while (sampling.get()) {
                peakHeap.accumulateAndGet(runtime.totalMemory() - runtime.freeMemory(), ::maxOf)
                Thread.sleep(5)
            }
        }
        val elapsed = mutableListOf<Long>()
        try {
            repeat(runs) {
                val started = System.nanoTime()
                Passphrase.derive(passphrase, params).close()
                elapsed += (System.nanoTime() - started) / 1_000_000L
            }
        } finally {
            sampling.set(false)
            sampler.join()
        }

        val report = JSONObject()
            .put("device", android.os.Build.MODEL)
            .put("api", android.os.Build.VERSION.SDK_INT)
            .put("cpu_abi", android.os.Build.SUPPORTED_ABIS.firstOrNull())
            .put("memory_mib", memoryKib / 1024)
            .put("iterations", iterations)
            .put("runs_ms", JSONArray(elapsed))
            .put("first_run_ms", elapsed.first())
            .put("median_ms", elapsed.sorted()[elapsed.size / 2])
            .put("heap_limit_bytes", runtime.maxMemory())
            .put("heap_before_bytes", heapBefore)
            .put("sampled_peak_heap_bytes", peakHeap.get())
            .put("measurement_note", "5 ms heap samples; first run includes class loading")
        Log.i("KdfTiming", report.toString())
        PlatformTestStorageRegistry.getInstance().openOutputFile("kdf-timing.json").use {
            it.write(report.toString(2).toByteArray())
        }
    }
}
