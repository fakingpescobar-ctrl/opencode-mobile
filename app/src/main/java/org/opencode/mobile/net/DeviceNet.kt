package org.opencode.mobile.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

data class NetInterfaceSnapshot(
    val name: String,
    val up: Boolean,
    val loopback: Boolean,
    val ipv4: List<String>,
    val ipv6: List<String>,
)

data class ActiveNetworkSnapshot(
    val interfaceName: String?,
    val addresses: List<String>,
    val gateways: List<String>,
    val dnsServers: List<String>,
)

data class DeviceNetSnapshot(
    val interfaces: List<NetInterfaceSnapshot>,
    val active: ActiveNetworkSnapshot?,
    val timestamp: Long,
)

internal object DeviceNetWire {
    fun toJson(snapshot: DeviceNetSnapshot): JSONObject {
        return JSONObject()
            .put("interfaces", interfacesJson(snapshot.interfaces))
            .put("active", activeJson(snapshot.active))
            .put("timestamp", snapshot.timestamp)
    }

    fun formatAddress(
        hostAddress: String?,
        prefixLength: Int,
    ): String {
        val host = hostAddress.orEmpty().substringBefore('%')
        return "$host/$prefixLength"
    }

    private fun interfacesJson(items: List<NetInterfaceSnapshot>): JSONArray {
        val out = JSONArray()
        for (item in items) {
            out.put(interfaceJson(item))
        }
        return out
    }

    private fun interfaceJson(item: NetInterfaceSnapshot): JSONObject {
        return JSONObject()
            .put("name", item.name)
            .put("up", item.up)
            .put("loopback", item.loopback)
            .put("ipv4", stringArray(item.ipv4))
            .put("ipv6", stringArray(item.ipv6))
    }

    private fun activeJson(active: ActiveNetworkSnapshot?): Any {
        val value = active ?: return JSONObject.NULL
        return JSONObject()
            .put("interfaceName", value.interfaceName ?: JSONObject.NULL)
            .put("addresses", stringArray(value.addresses))
            .put("gateways", stringArray(value.gateways))
            .put("dnsServers", stringArray(value.dnsServers))
    }

    private fun stringArray(values: List<String>): JSONArray {
        val out = JSONArray()
        for (value in values) {
            out.put(value)
        }
        return out
    }
}

internal object DeviceNetCollector {
    fun collect(
        context: Context,
        timestamp: Long,
    ): DeviceNetSnapshot {
        return DeviceNetSnapshot(
            interfaces = collectInterfaces(),
            active = collectActive(context),
            timestamp = timestamp,
        )
    }

    private fun collectInterfaces(): List<NetInterfaceSnapshot> {
        val found = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        val items = mutableListOf<NetInterfaceSnapshot>()
        for (iface in found.toList()) {
            items.add(snapshotInterface(iface))
        }
        return items
    }

    private fun snapshotInterface(iface: NetworkInterface): NetInterfaceSnapshot {
        val ipv4 = mutableListOf<String>()
        val ipv6 = mutableListOf<String>()
        for (addr in iface.interfaceAddresses) {
            val value =
                DeviceNetWire.formatAddress(
                    addr.address?.hostAddress,
                    addr.networkPrefixLength.toInt(),
                )
            val ip = addr.address
            when (ip) {
                is Inet4Address -> ipv4.add(value)
                is Inet6Address -> ipv6.add(value)
                else -> Unit
            }
        }
        return NetInterfaceSnapshot(
            name = iface.name,
            up = safeUp(iface),
            loopback = safeLoopback(iface),
            ipv4 = ipv4,
            ipv6 = ipv6,
        )
    }

    private fun safeUp(iface: NetworkInterface): Boolean {
        return runCatching { iface.isUp }.getOrDefault(false)
    }

    private fun safeLoopback(iface: NetworkInterface): Boolean {
        return runCatching { iface.isLoopback }.getOrDefault(false)
    }

    private fun collectActive(context: Context): ActiveNetworkSnapshot? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val props = manager?.activeNetwork?.let { network -> manager.getLinkProperties(network) }
        return props?.let { snapshotActive(it) }
    }

    private fun snapshotActive(props: LinkProperties): ActiveNetworkSnapshot {
        val addresses = mutableListOf<String>()
        for (link in props.linkAddresses) {
            val formatted =
                DeviceNetWire.formatAddress(
                    link.address?.hostAddress,
                    link.prefixLength,
                )
            addresses.add(formatted)
        }
        val gateways = linkedSetOf<String>()
        for (route in props.routes) {
            val gateway = route.gateway?.hostAddress?.substringBefore('%')
            if (!gateway.isNullOrEmpty()) {
                gateways.add(gateway)
            }
        }
        val dns = mutableListOf<String>()
        for (server in props.dnsServers) {
            val host = server.hostAddress?.substringBefore('%')
            if (!host.isNullOrEmpty()) {
                dns.add(host)
            }
        }
        return ActiveNetworkSnapshot(
            interfaceName = props.interfaceName,
            addresses = addresses,
            gateways = gateways.toList(),
            dnsServers = dns,
        )
    }
}
