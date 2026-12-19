package ir.solina.files.core.fs

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Test

class LocalReadBenchmarkTest {
    @Test fun compareLocalEngines() = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        LocalReadBenchmark.run(cache) { Log.i("SolinaBench", it) }
    }
}
