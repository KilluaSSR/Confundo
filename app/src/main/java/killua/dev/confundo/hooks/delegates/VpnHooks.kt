package killua.dev.confundo.hooks.delegates

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import com.highcapable.yukihookapi.hook.param.PackageParam
import killua.dev.confundo.hooks.HookDelegate
import killua.dev.confundo.ui.pages.home.FieldKeys
import java.io.File
import java.io.FileInputStream
import java.net.NetworkInterface
import java.util.Collections

object VpnHooks : HookDelegate {

    private val vpnPrefixes = listOf("tun", "ppp", "pptp", "tap", "wg", "ipsec", "utun", "clat")
    private val proxyProperties = setOf(
        "http.proxyHost",
        "http.proxyPort",
        "https.proxyHost",
        "https.proxyPort",
        "socksProxyHost",
        "socksProxyPort",
        "http.nonProxyHosts",
    )

    private fun isVpnIface(name: String?): Boolean {
        val n = name?.lowercase() ?: return false
        return vpnPrefixes.any { n.startsWith(it) }
    }

    override fun PackageParam.apply(fields: Map<String, String>) {
        if (fields[FieldKeys.HIDE_VPN]?.toBooleanStrictOrNull() != true) return

        // 1. NetworkCapabilities: 隐藏 TRANSPORT_VPN (4)，补全 NET_CAPABILITY_NOT_VPN (15)
        NetworkCapabilities::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "hasTransport" }.all()
                    beforeHook {
                        if ((args.firstOrNull() as? Int) == NetworkCapabilities.TRANSPORT_VPN) {
                            result = false
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "hasCapability" }.all()
                    beforeHook {
                        if ((args.firstOrNull() as? Int) == NetworkCapabilities.NET_CAPABILITY_NOT_VPN) {
                            result = true
                        }
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getTransportTypes"; emptyParam() }
                    afterHook {
                        val arr = result as? IntArray ?: return@afterHook
                        if (arr.contains(NetworkCapabilities.TRANSPORT_VPN)) {
                            result = arr.filter { it != NetworkCapabilities.TRANSPORT_VPN }.toIntArray()
                        }
                    }
                }
            }
        }

        // 2. ConnectivityManager: 抹除 TYPE_VPN (17) 及系统默认代理
        @Suppress("DEPRECATION")
        val typeVpn = ConnectivityManager.TYPE_VPN
        ConnectivityManager::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getNetworkInfo" }.all()
                    beforeHook {
                        if ((args.firstOrNull() as? Int) == typeVpn) result = null
                    }
                    afterHook {
                        @Suppress("DEPRECATION")
                        val info = result as? NetworkInfo ?: return@afterHook
                        @Suppress("DEPRECATION")
                        if (info.type == typeVpn) result = null
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getAllNetworkInfo"; emptyParam() }
                    afterHook {
                        @Suppress("DEPRECATION", "UNCHECKED_CAST")
                        val arr = result as? Array<NetworkInfo> ?: return@afterHook
                        @Suppress("DEPRECATION")
                        result = arr.filter { it.type != typeVpn }.toTypedArray()
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getActiveNetworkInfo"; emptyParam() }
                    afterHook {
                        @Suppress("DEPRECATION")
                        val info = result as? NetworkInfo ?: return@afterHook
                        @Suppress("DEPRECATION")
                        if (info.type == typeVpn) result = null
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getDefaultProxy"; emptyParam() }
                    beforeHook { result = null }
                }
            }
        }

        // 3. LinkProperties: 隐藏 VPN 网卡名与 HTTP 代理
        LinkProperties::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getInterfaceName"; emptyParam() }
                    afterHook {
                        if (isVpnIface(result as? String)) result = "wlan0"
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getHttpProxy"; emptyParam() }
                    beforeHook { result = null }
                }
            }
        }

        // 4. JVM 系统代理属性: System.getProperty("http.proxyHost" / "http.proxyPort" / ...)
        System::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getProperty"; paramCount = 1 }
                    beforeHook {
                        val key = args.firstOrNull() as? String ?: return@beforeHook
                        if (key in proxyProperties) result = null
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getProperty"; paramCount = 2 }
                    beforeHook {
                        val key = args.firstOrNull() as? String ?: return@beforeHook
                        if (key in proxyProperties) result = args.getOrNull(1) as? String
                    }
                }
            }
        }

        // 5. NetworkInterface: 过滤 tun*/ppp*/wg* 等虚拟网卡
        NetworkInterface::class.java.hook {
            runCatching {
                injectMember {
                    method { name = "getNetworkInterfaces"; emptyParam() }
                    afterHook {
                        @Suppress("UNCHECKED_CAST")
                        val en = result as? java.util.Enumeration<NetworkInterface> ?: return@afterHook
                        val filtered = en.toList().filterNot { isVpnIface(it.name) }
                        result = Collections.enumeration(filtered)
                    }
                }
            }
            runCatching {
                injectMember {
                    method { name = "getByName" }.all()
                    beforeHook {
                        if (isVpnIface(args.firstOrNull() as? String)) result = null
                    }
                }
            }
        }

        // 6. /proc/net/route 与 /proc/net/dev 过滤虚拟网卡行（Java 层回退）
        FileInputStream::class.java.hook {
            runCatching {
                injectMember {
                    constructor { param(File::class.java) }
                    afterHook {
                        val file = args.firstOrNull() as? File ?: return@afterHook
                        if (file.path != "/proc/net/route" && file.path != "/proc/net/dev") return@afterHook
                        val cleaned = runCatching {
                            File(file.path).readLines().filterNot { line ->
                                val token = line.trimStart().substringBefore('\t').substringBefore(':').substringBefore(' ')
                                isVpnIface(token)
                            }.joinToString("\n", postfix = "\n")
                        }.getOrNull() ?: return@afterHook
                        val tmp = File.createTempFile("cfd_net_", null).apply {
                            deleteOnExit()
                            writeBytes(cleaned.toByteArray())
                        }
                        runCatching {
                            val fdField = FileInputStream::class.java.getDeclaredField("fd").apply { isAccessible = true }
                            val newStream = FileInputStream(tmp)
                            fdField.set(instanceOrNull ?: return@afterHook, fdField.get(newStream))
                        }
                    }
                }
            }
        }
    }
}
