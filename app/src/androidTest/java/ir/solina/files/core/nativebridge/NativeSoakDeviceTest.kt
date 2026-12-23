package ir.solina.files.core.nativebridge

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Process
import android.system.Os
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import ir.solina.files.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import org.junit.Test

class NativeSoakDeviceTest {
    @Test fun physicalStats(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit solina.physical=true required", args.getString("solina.physical") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val volume = args.getString("solina.volume", "internal")
        val parent = if (volume == "internal") context.cacheDir else {
            require(volume.startsWith("external:"))
            requireNotNull(context.getExternalFilesDirs(null).getOrNull(volume.substringAfter(':').toInt()))
        }
        val battery = context.getSystemService(BatteryManager::class.java)
        val power = context.getSystemService(android.os.PowerManager::class.java)
        fun thermal() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power?.currentThermalStatus else null
        val before = Process.getElapsedCpuTime()
        Log.i("SolinaSoak", "device=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} abi=${Build.SUPPORTED_ABIS.joinToString()} build=${BuildConfig.BUILD_TYPE} volume=$volume chargeBefore=${battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)} thermalBefore=${thermal()}")
        try {
            withContext(Dispatchers.IO) {
                PhysicalStatsFixture.run(parent, allocatedBytes =
                    { file -> runCatching { Os.stat(file.path).st_blocks * 512L }.getOrNull() },
                    report = { Log.i("SolinaSoak", it) })
            }
        } finally {
            Log.i("SolinaSoak", "cpuMs=${Process.getElapsedCpuTime() - before} chargeAfter=${battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)} thermalAfter=${thermal()}")
        }
    }

    @Test fun selectedVolume(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        // Never run the intensive storage benchmark during ordinary test suites.
        assumeTrue("Explicit solina.soak=smoke|stress|full required", args.containsKey("solina.soak"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val volume = args.getString("solina.volume", "internal")
        val external = context.getExternalFilesDirs(null)
        external.forEachIndexed { index, dir ->
            if (dir != null) Log.i("SolinaSoak", "external:$index mounted=${Environment.getExternalStorageState(dir)} " +
                "removable=${Environment.isExternalStorageRemovable(dir)} freeBytes=${dir.usableSpace}")
        }
        val parent = if (volume == "internal") context.cacheDir else {
            require(volume.startsWith("external:")) { "Use internal or external:<index>" }
            val index = volume.substringAfter(':').toInt()
            requireNotNull(external.getOrNull(index)) { "Volume not mounted or unavailable" }
        }
        val named = NativeSoak.Profile.named(requireNotNull(args.getString("solina.soak")))
        val profile = named.copy(rounds = args.getString("solina.rounds")?.toInt() ?: named.rounds,
            largeMiB = args.getString("solina.largeMiB")?.toInt() ?: named.largeMiB)
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        fun charge(): Int = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val chargeBefore = charge()
        val cpuBefore = Process.getElapsedCpuTime()
        Log.i("SolinaSoak", "device=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} " +
            "abi=${Build.SUPPORTED_ABIS.joinToString()} build=${BuildConfig.BUILD_TYPE} " +
            "lowRam=${manager.isLowRamDevice} ramBytes=${memory.totalMem} volume=$volume " +
            "freeBytes=${parent.usableSpace} chargeCounterBefore=$chargeBefore")
        try {
            withContext(Dispatchers.IO) {
                NativeSoak.run(parent, profile, args.getString("solina.logical") == "true",
                    { file -> runCatching { Os.stat(file.path).st_blocks * 512L }.getOrNull() },
                    { Log.i("SolinaSoak", it) })
            }
        } finally {
            Log.i("SolinaSoak", "cpuMs=${Process.getElapsedCpuTime() - cpuBefore} " +
                "chargeCounterAfter=${charge()} (microAh; unsupported may return Int.MIN_VALUE)")
        }
    }
}
