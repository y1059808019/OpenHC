package io.github.gcbond.openhc.platform.wifi

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ResultReceiver
import android.provider.Settings
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.security.SecureRandom
import java.util.BitSet

/**
 * 安卓 8.0 以下（API 21～25）开热点用的旧接口。
 *
 * - **安卓 5.0～6.0（API 21～23）**：走 `WifiManager.setWifiApEnabled(WifiConfiguration, boolean)`，`Tethering` 服务会跟着给热点网卡配网关地址和 DHCP。
 * - **安卓 7.0～7.1（API 24～25）**：AOSP 把热点共享迁到了 `IConnectivityManager.startTethering(TETHERING_WIFI, ResultReceiver, boolean)`。
 *   在这两代系统（如比亚迪 DiLink 1.0 / Android 7.1.2）上直接调 `WifiManager.setWifiApEnabled` 只会拉起 `hostapd` 射频（`getWifiApState()` 变成
 *   `WIFI_AP_STATE_ENABLED`），但**不会触发 `Tethering` 给 `wlan0` 分配 `192.168.43.1` 网关地址和 DHCP**，表现为「热点开好了，但网卡上一直没有地址」。
 *   两处系统服务内部校验的都是同一个 `ConnectivityManager.enforceTetherChangePermission`（无运营商锁的车机上即 `WRITE_SETTINGS` appop），
 *   因此在 API 24～25 上优先走 `startTethering` / `stopTethering`，找不到或不支持时再退回 `setWifiApEnabled`。
 */
object LegacyHotspot {
    /** 热点名前缀，后面接 4 位数字。 */
    private const val SSID_PREFIX = "OpenHC-"

    /** 热点密码长度（WPA2 要求 8 位以上）。 */
    private const val PASSPHRASE_LENGTH = 8

    /** WiFi 共享网络类型编号（`ConnectivityManager.TETHERING_WIFI`）。 */
    private const val TETHERING_WIFI = 0

    /** 只有安卓 8.0 以下才走这里。 */
    fun isLegacy(sdkInt: Int): Boolean = sdkInt < Build.VERSION_CODES.O

    /** 安卓 7.0～7.1（API 24～25）优先走 `IConnectivityManager.startTethering`，否则热点网卡不会分配 IPv4 网关地址。 */
    fun usesTethering(sdkInt: Int): Boolean = sdkInt in Build.VERSION_CODES.N until Build.VERSION_CODES.O

    /** 这个系统版本走旧接口时还要不要用户去系统设置里授权 `WRITE_SETTINGS`（安卓 6.0 起要）。 */
    fun needsWriteSettings(sdkInt: Int): Boolean = sdkInt in Build.VERSION_CODES.M until Build.VERSION_CODES.O

    /** 旧接口能不能用（反射找得到 `setWifiApEnabled`）。找不到时无线连接只能用新接口。 */
    fun available(): Boolean = try {
        setApMethod() != null
    } catch (e: RuntimeException) {
        false
    }

    /**
     * 生成一份热点配置：WPA2-PSK、2.4 GHz、由系统挑信道。
     *
     * `apBand`、`apChannel` 是隐藏字段（不在公开 SDK 里），不写就是它们的默认值 0 = 2.4 GHz、0 = 由系统挑信道，
     * 所以这里不用反射去设，只读的时候才反射（见 [bandHint]）。
     */
    @Suppress("DEPRECATION")
    fun configuration(random: SecureRandom = SecureRandom()): WifiConfiguration {
        val config = WifiConfiguration()
        config.SSID = SSID_PREFIX + (1000 + random.nextInt(9000))
        config.preSharedKey = randomPassphrase(random)
        config.allowedKeyManagement = BitSet().apply { set(WifiConfiguration.KeyMgmt.WPA2_PSK) }
        return config
    }

    /** 读旧配置里的频段、信道（隐藏字段，反射读；读不到传 null）。频段 0 = 2.4 GHz、1 = 5 GHz。 */
    fun bandHint(config: WifiConfiguration?): HotspotBandHint? {
        if (config == null) return null
        return LocalHotspotRules.bandHintFromLegacy(
            intField(config, "apBand"),
            intField(config, "apChannel"),
        )
    }

    private fun intField(target: Any, name: String): Int? = try {
        target.javaClass.getField(name).getInt(target)
    } catch (e: NoSuchFieldException) {
        null
    } catch (e: IllegalAccessException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    private fun randomPassphrase(random: SecureRandom): String =
        (1..PASSPHRASE_LENGTH).map { DIGITS[random.nextInt(DIGITS.length)] }.joinToString("")

    /**
     * 安卓 7.0～7.1 走 `IConnectivityManager.startTethering` 开启带网关地址与 DHCP 的完整热点。
     * - 系统现有热点配置已有合法网络名与 WPA2 口令时直接沿用（保留车机原本的 5 GHz 等设置，不改写车主配置）；
     * - 系统现有热点无口令（开放热点）或读不到网络名时，先用 `setWifiApConfiguration` 写入 [fallbackConfig]。
     *
     * 返回系统是否收下了请求；找不到 `startTethering` 接口时返回 `null`，由调用方退回 [enable]。
     * @throws SecurityException 权限不足（如未授予 `WRITE_SETTINGS` 或系统要求 `TETHER_PRIVILEGED`）。
     */
    @Suppress("DEPRECATION")
    fun startTethering(
        context: Context,
        wifiManager: WifiManager,
        fallbackConfig: WifiConfiguration,
        onResult: (Int) -> Unit = {},
    ): Boolean? {
        val service = connectivityService(context) ?: return null
        val method4 = findMethod(
            service,
            "startTethering",
            Int::class.javaPrimitiveType!!,
            ResultReceiver::class.java,
            Boolean::class.javaPrimitiveType!!,
            String::class.java,
        )
        val method3 = if (method4 == null) {
            findMethod(
                service,
                "startTethering",
                Int::class.javaPrimitiveType!!,
                ResultReceiver::class.java,
                Boolean::class.javaPrimitiveType!!,
            )
        } else {
            null
        }
        val startMethod = method4 ?: method3 ?: return null

        val existing = currentConfiguration(wifiManager)
        if (existing == null || LocalHotspotRules.networkName(existing.SSID) == null || existing.preSharedKey.isNullOrEmpty()) {
            setApConfiguration(wifiManager, fallbackConfig)
        }

        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                onResult(resultCode)
            }
        }
        return try {
            if (method4 != null) {
                startMethod.invoke(service, TETHERING_WIFI, receiver, false, context.packageName)
            } else {
                startMethod.invoke(service, TETHERING_WIFI, receiver, false)
            }
            true
        } catch (e: InvocationTargetException) {
            when (val cause = e.cause) {
                is SecurityException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IllegalStateException("startTethering 失败：${cause?.javaClass?.simpleName}：${cause?.message}", cause)
            }
        } catch (e: IllegalAccessException) {
            null
        }
    }

    /** 关掉 `startTethering` 打开的 WiFi 热点；找不到接口返回 false。 */
    fun stopTethering(context: Context): Boolean {
        val service = connectivityService(context) ?: return false
        val method2 = findMethod(service, "stopTethering", Int::class.javaPrimitiveType!!, String::class.java)
        val method1 = if (method2 == null) findMethod(service, "stopTethering", Int::class.javaPrimitiveType!!) else null
        val stopMethod = method2 ?: method1 ?: return false
        return try {
            if (method2 != null) {
                stopMethod.invoke(service, TETHERING_WIFI, context.packageName)
            } else {
                stopMethod.invoke(service, TETHERING_WIFI)
            }
            true
        } catch (_: ReflectiveOperationException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    /** 写入系统热点配置（仅当车机原本未配置热点口令时使用）。 */
    private fun setApConfiguration(manager: WifiManager, config: WifiConfiguration): Boolean = try {
        val method = WifiManager::class.java.getMethod("setWifiApConfiguration", WifiConfiguration::class.java)
        method.invoke(manager, config) as? Boolean ?: false
    } catch (_: ReflectiveOperationException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun connectivityService(context: Context): Any? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            try {
                val field = ConnectivityManager::class.java.getDeclaredField("mService")
                field.isAccessible = true
                field.get(cm)?.let { return it }
            } catch (_: ReflectiveOperationException) {
            } catch (_: RuntimeException) {
            }
        }
        return try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, Context.CONNECTIVITY_SERVICE) as? IBinder ?: return null
            Class.forName("android.net.IConnectivityManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun findMethod(target: Any, name: String, vararg types: Class<*>): Method? = try {
        target.javaClass.getMethod(name, *types)
    } catch (_: NoSuchMethodException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    /**
     * 开或关热点。[config] 为 null 表示关掉。返回系统有没有收下这次调用（`false` = 系统说没成功）。
     *
     * @throws SecurityException 没有 `CHANGE_WIFI_STATE`，或安卓 6.0 起没有 `WRITE_SETTINGS`。
     * @throws UnsupportedOperationException 这个系统没有旧接口（安卓 8.0 起）。
     */
    @SuppressLint("MissingPermission")
    fun enable(manager: WifiManager, config: WifiConfiguration?, enabled: Boolean): Boolean {
        val method = setApMethod() ?: throw UnsupportedOperationException("这个系统没有 setWifiApEnabled（安卓 8.0 起用本地热点）")
        return try {
            method.invoke(manager, config, enabled) as? Boolean ?: false
        } catch (e: InvocationTargetException) {
            when (val cause = e.cause) {
                is SecurityException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IllegalStateException("开热点失败：${cause?.javaClass?.simpleName}：${cause?.message}", cause)
            }
        } catch (e: IllegalAccessException) {
            throw UnsupportedOperationException("读不到旧的热点接口：${e.message}", e)
        }
    }

    /** 热点现在的状态（`WIFI_AP_STATE_ENABLED` 等）；读不到返回 -1。 */
    fun state(manager: WifiManager): Int = try {
        val method = WifiManager::class.java.getMethod("getWifiApState")
        method.invoke(manager) as? Int ?: -1
    } catch (e: ReflectiveOperationException) {
        -1
    } catch (e: RuntimeException) {
        -1
    }

    /** 系统现在的热点配置（读回来核对名字和密码）；读不到返回 null。 */
    fun currentConfiguration(manager: WifiManager): WifiConfiguration? = try {
        val method = WifiManager::class.java.getMethod("getWifiApConfiguration")
        method.invoke(manager) as? WifiConfiguration
    } catch (e: ReflectiveOperationException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** 反射拿 `setWifiApEnabled(WifiConfiguration, boolean)`；拿不到返回 null。 */
    private fun setApMethod(): Method? = try {
        WifiManager::class.java.getMethod("setWifiApEnabled", WifiConfiguration::class.java, Boolean::class.javaPrimitiveType)
    } catch (e: NoSuchMethodException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** 打开车机系统「个人热点 / 共享网络」设置页，让车主只需点一下开关。 */
    fun openHotspotSettings(context: Context): Boolean {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings")),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            } catch (_: RuntimeException) {
            }
        }
        return false
    }

    /** 检测到系统热点就绪后，把本应用拉回前台继续投屏（安卓 7.x 允许后台服务拉起）。 */
    fun bringAppToForeground(context: Context) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        launch.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
        )
        try {
            context.startActivity(launch)
        } catch (_: RuntimeException) {
        }
    }

    private const val DIGITS = "0123456789"
}
