package moe.shizuku.manager.starter

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbClient
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import moe.shizuku.manager.utils.EnvironmentUtils
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Runs the starter through the local adbd without UI. Blocking, call off the main thread.
 */
object AdbStarter {

    private const val TAG = "AdbStarter"

    // Bounds blocking reads, e.g. adbd waiting for the user to authorize the key.
    private const val SO_TIMEOUT_MS = 30_000

    /**
     * Tries the wireless debugging port first, then the adb tcp port.
     * Returns true if the starter exited successfully.
     */
    fun start(context: Context): Boolean {
        val key = try {
            AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
        } catch (e: Throwable) {
            Log.w(TAG, "Can't load adb key", e)
            return false
        }

        val ports = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                findTlsPort(context).takeIf { it > 0 }?.let(::add)
            }
            EnvironmentUtils.getAdbTcpPort().takeIf { it > 0 }?.let(::add)
        }
        return ports.distinct().any { runStarter(key, it) }
    }

    private fun runStarter(key: AdbKey, port: Int): Boolean {
        val output = StringBuilder()
        return try {
            AdbClient("127.0.0.1", port, key, SO_TIMEOUT_MS).use { client ->
                client.connect()
                client.shellCommand(Starter.internalCommand) { output.append(String(it)) }
            }
            output.contains("info: shizuku_starter exit with 0")
        } catch (e: Throwable) {
            Log.w(TAG, "Start via port $port failed", e)
            false
        }.also {
            if (!it) Log.w(TAG, "Starter output: $output")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun findTlsPort(context: Context): Int {
        if (Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) != 1) return -1

        var port = -1
        val latch = CountDownLatch(1)
        val adbMdns = AdbMdns(context, AdbMdns.TLS_CONNECT) {
            if (it > 0) {
                port = it
                latch.countDown()
            }
        }
        adbMdns.start()
        latch.await(3, TimeUnit.SECONDS)
        adbMdns.stop()
        return port
    }
}
