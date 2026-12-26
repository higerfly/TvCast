package com.example.tvcast

import java.net.*
import java.util.UUID
import kotlin.concurrent.thread

/** 最小化的 DLNA MediaRenderer：SSDP 发现 + HTTP/SOAP 控制 */
class Dlna(private val name: String, private val handler: (String, Map<String, String>) -> Map<String, String>) {
    private val uuid = "uuid:" + UUID.nameUUIDFromBytes(name.toByteArray())
    private val services = listOf("AVTransport", "RenderingControl", "ConnectionManager")
    private val deviceType = "urn:schemas-upnp-org:device:MediaRenderer:1"
    private val targets = listOf("upnp:rootdevice", uuid, deviceType) + services.map { "urn:schemas-upnp-org:service:$it:1" }
    private var server: ServerSocket? = null
    private var ssdp: MulticastSocket? = null
    @Volatile private var running = false
    var ip = ""; private set

    fun start(): Boolean = try {
        val (nic, addr) = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
            .flatMap { n -> n.inetAddresses.toList().filterIsInstance<Inet4Address>().map { n to it } }.first()
        ip = addr.hostAddress!!
        val http = ServerSocket(0).also { server = it }
        val group = InetSocketAddress("239.255.255.250", 1900)
        val udp = MulticastSocket(1900).also { ssdp = it }
        udp.networkInterface = nic
        udp.joinGroup(group, nic)
        running = true
        thread { while (running) runCatching { val s = http.accept(); thread { runCatching { serve(s) } } } }
        thread {
            val buf = ByteArray(2048)
            while (running) runCatching {
                val p = DatagramPacket(buf, buf.size)
                udp.receive(p)
                val msg = String(p.data, 0, p.length)
                if (!msg.startsWith("M-SEARCH")) return@runCatching
                val st = Regex("(?im)^ST:\\s*(.+?)\\s*$").find(msg)?.groupValues?.get(1)
                targets.filter { st == "ssdp:all" || st == it }.forEach {
                    send(udp, "HTTP/1.1 200 OK\r\nEXT:\r\nST: $it\r\n" + common(it), p.socketAddress)
                }
            }
        }
        thread {
            while (running) {
                runCatching { targets.forEach {
                    send(udp, "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNTS: ssdp:alive\r\nNT: $it\r\n" + common(it), group)
                } }
                Thread.sleep(10_000)
            }
        }
        true
    } catch (e: Exception) { stop(); false }

    fun stop() { running = false; ssdp?.close(); server?.close() }

    private fun common(t: String) = "USN: ${if (t == uuid) uuid else "$uuid::$t"}\r\n" +
        "LOCATION: http://$ip:${server!!.localPort}/desc.xml\r\nCACHE-CONTROL: max-age=1800\r\nSERVER: Android UPnP/1.0 TvCast/1.0\r\n\r\n"

    private fun send(s: MulticastSocket, text: String, to: SocketAddress) {
        val b = text.toByteArray()
        s.send(DatagramPacket(b, b.size, to))
    }

    private fun serve(socket: Socket) = socket.use { s ->
        s.soTimeout = 5000
        val input = s.getInputStream().buffered()
        fun line(): String {
            val out = StringBuilder()
            while (true) { val c = input.read(); if (c < 0 || c == '\n'.code) break; if (c != '\r'.code) out.append(c.toChar()) }
            return out.toString()
        }
        val request = line().split(" ")
        if (request.size < 2) return@use
        val headers = generateSequence { line().ifEmpty { null } }.toList()
            .associate { it.substringBefore(":").uppercase() to it.substringAfter(":").trim() }
        val body = ByteArray((headers["CONTENT-LENGTH"]?.toInt() ?: 0).coerceIn(0, 200_000))
        var read = 0
        while (read < body.size) { val n = input.read(body, read, body.size - read); if (n < 0) break; read += n }
        val (method, path) = request
        var extra = ""
        val reply = when {
            method == "SUBSCRIBE" -> { extra = "SID: uuid:${UUID.randomUUID()}\r\nTIMEOUT: Second-1800\r\n"; "" }
            method == "POST" -> soap(headers["SOAPACTION"].orEmpty().trim('"'), String(body))
            path == "/desc.xml" -> description()
            path.endsWith(".xml") -> scpd(path.removePrefix("/").removeSuffix(".xml"))
            else -> ""
        }.toByteArray()
        s.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nCONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nCONTENT-LENGTH: ${reply.size}\r\n${extra}CONNECTION: close\r\n\r\n".toByteArray())
            write(reply); flush()
        }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun unesc(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    private fun soap(header: String, body: String): String {
        val service = header.substringBefore("#")
        val action = header.substringAfter("#")
        val args = Regex("<(\\w+)(?:\\s[^>]*)?>([^<]*)</\\1>").findAll(body).associate { it.groupValues[1] to unesc(it.groupValues[2].trim()) }
        val out = handler(action, args).entries.joinToString("") { "<${it.key}>${esc(it.value)}</${it.key}>" }
        return "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:${action}Response xmlns:u=\"$service\">$out</u:${action}Response></s:Body></s:Envelope>"
    }

    private fun description() = "<?xml version=\"1.0\"?><root xmlns=\"urn:schemas-upnp-org:device-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion>" +
        "<device><deviceType>$deviceType</deviceType><friendlyName>${esc(name)}</friendlyName><manufacturer>TvCast</manufacturer>" +
        "<modelName>TvCast</modelName><UDN>$uuid</UDN><serviceList>" + services.joinToString("") {
            "<service><serviceType>urn:schemas-upnp-org:service:$it:1</serviceType><serviceId>urn:upnp-org:serviceId:$it</serviceId>" +
            "<SCPDURL>/$it.xml</SCPDURL><controlURL>/ctl/$it</controlURL><eventSubURL>/evt/$it</eventSubURL></service>"
        } + "</serviceList></device></root>"

    /** 格式：动作:输入参数;输出参数 */
    private fun scpd(service: String): String {
        val spec = when (service) {
            "AVTransport" -> listOf("SetAVTransportURI:InstanceID,CurrentURI,CurrentURIMetaData;", "Play:InstanceID,Speed;",
                "Pause:InstanceID;", "Stop:InstanceID;", "Seek:InstanceID,Unit,Target;",
                "GetTransportInfo:InstanceID;CurrentTransportState,CurrentTransportStatus,CurrentSpeed",
                "GetPositionInfo:InstanceID;Track,TrackDuration,TrackMetaData,TrackURI,RelTime,AbsTime,RelCount,AbsCount",
                "GetMediaInfo:InstanceID;NrTracks,MediaDuration,CurrentURI,CurrentURIMetaData")
            "RenderingControl" -> listOf("SetVolume:InstanceID,Channel,DesiredVolume;", "GetVolume:InstanceID,Channel;CurrentVolume",
                "SetMute:InstanceID,Channel,DesiredMute;", "GetMute:InstanceID,Channel;CurrentMute")
            else -> listOf("GetProtocolInfo:;Source,Sink")
        }
        val vars = mutableSetOf<String>()
        val actions = spec.joinToString("") { line ->
            val (action, rest) = line.split(":")
            val args = rest.split(";").mapIndexed { i, group ->
                group.split(",").filter { it.isNotEmpty() }.joinToString("") {
                    vars.add(it)
                    "<argument><name>$it</name><direction>${if (i == 0) "in" else "out"}</direction><relatedStateVariable>A_ARG_TYPE_$it</relatedStateVariable></argument>"
                }
            }.joinToString("")
            "<action><name>$action</name><argumentList>$args</argumentList></action>"
        }
        val table = vars.joinToString("") { "<stateVariable sendEvents=\"no\"><name>A_ARG_TYPE_$it</name><dataType>string</dataType></stateVariable>" }
        return "<?xml version=\"1.0\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion>" +
            "<actionList>$actions</actionList><serviceStateTable>$table</serviceStateTable></scpd>"
    }
}
