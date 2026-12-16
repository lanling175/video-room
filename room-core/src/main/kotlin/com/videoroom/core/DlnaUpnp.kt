package com.videoroom.core

import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** The deliberately small, non-proxying UPnP surface of the opt-in local renderer. */
object DlnaUpnp {
    const val DEVICE = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"
    const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val MAX_SOAP_BYTES = 16 * 1024
    private const val SOAP = "http://schemas.xmlsoap.org/soap/envelope/"
    private const val MAX_URL_BYTES = 4096
    private val xmlName = Regex("[A-Za-z][A-Za-z0-9_]{0,47}")

    data class Action(val name: String, val arguments: Map<String, String>, val service: String = AV_TRANSPORT)
    data class Description(val uuid: String, val name: String, val host: String, val port: Int) {
        val baseUrl: String get() = "http://${if (':' in host && !host.startsWith('[')) "[$host]" else host}:$port"
    }

    /** No DNS lookup or media fetch: private LAN media is allowed, local/ambiguous address literals are not. */
    fun validateDirectUrl(raw: String): String {
        require(raw.length in 1..MAX_URL_BYTES && raw.toByteArray(Charsets.UTF_8).size <= MAX_URL_BYTES &&
            raw.none { it.isISOControl() || it.isWhitespace() || it == '\\' }) { "投屏地址为空、过长或含有非法字符" }
        val uri = try { URI(raw) } catch (_: Exception) { throw IllegalArgumentException("投屏地址格式无效") }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        require(scheme == "http" || scheme == "https") { "仅支持可直接播放的 HTTP/HTTPS 视频地址" }
        require(!uri.isOpaque && uri.rawUserInfo == null && uri.rawFragment == null &&
            (uri.port == -1 || uri.port in 1..65535)) { "投屏地址不能包含账号信息或片段" }
        var host = requireNotNull(uri.host) { "投屏地址缺少有效主机名" }.lowercase(Locale.ROOT).removeSuffix(".")
        require(host.isNotEmpty() && host != "localhost" && !host.endsWith(".localhost") &&
            host != "localhost.localdomain" && !host.endsWith(".localhost.localdomain")) { "不允许本机地址" }
        if (':' in host || host.all { it.isDigit() || it == '.' }) {
            val address = literalAddress(host)
            require(isAllowedMediaAddress(address)) { "不允许本机、链路本地、组播或保留地址" }
            host = if (address is Inet4Address) address.hostAddress!! else "[${address.hostAddress}]"
        } else {
            require(host.length <= 253 && host.split('.').all {
                it.length in 1..63 && it.first().isLetterOrDigit() && it.last().isLetterOrDigit() &&
                    it.all { c -> c in 'a'..'z' || c in '0'..'9' || c == '-' }
            }) { "投屏地址主机名无效" }
            // Reject legacy decimal/octal/hex IPv4 spellings interpreted differently by URL stacks.
            val last = host.substringAfterLast('.')
            require(!last.all(Char::isDigit) && !last.matches(Regex("0x[0-9a-f]+"))) { "不允许非标准 IP 地址" }
        }
        val port = uri.port.takeUnless { it == -1 || (scheme == "http" && it == 80) || (scheme == "https" && it == 443) }
        // Keep the encoded path and query intact; some media URLs sign them verbatim.
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val canonical = URI("$scheme://$host${port?.let { ":$it" }.orEmpty()}$path${uri.rawQuery?.let { "?$it" }.orEmpty()}")
            .toASCIIString()
        require(canonical.toByteArray(Charsets.US_ASCII).size <= MAX_URL_BYTES) { "投屏地址过长" }
        return canonical
    }

    /** Parse numeric addresses only; never turn an HTTP peer or a URL literal into a DNS query. */
    internal fun literalAddress(raw: String): InetAddress {
        val host = raw.removeSurrounding("[", "]")
        if (':' in host) {
            require(host.all { it in "0123456789abcdefABCDEF:." } && host.count { it == ':' } >= 2)
            if ('.' in host) literalAddress(host.substringAfterLast(':'))
            return InetAddress.getByName(host)
        }
        val parts = host.split('.')
        require(parts.size == 4 && parts.all {
            it.isNotEmpty() && it.length <= 3 && it.all { c -> c in '0'..'9' } &&
                (it.length == 1 || it[0] != '0') && it.toInt() in 0..255
        }) { "需要标准 IP 地址" }
        return InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
    }

    fun isAllowedMediaAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isMulticastAddress) return false
        val b = address.address.map { it.toInt() and 255 }
        if (address is Inet4Address) return b[0] !in setOf(0, 127) && b[0] < 224 &&
            !(b[0] == 100 && b[1] in 64..127) && !(b[0] == 192 && b[1] == 0 && b[2] in setOf(0, 2)) &&
            !(b[0] == 198 && (b[1] in 18..19 || b[1] == 51 && b[2] == 100)) &&
            !(b[0] == 203 && b[1] == 0 && b[2] == 113)
        // Accept global unicast and private ULA only, excluding transition/embedded IPv4 forms.
        return (b[0] and 0xfe == 0xfc || b[0] and 0xe0 == 0x20) &&
            !(b[0] == 0x20 && b[1] == 0x01 && (b[2] == 0 || b[2] == 0x0d && b[3] == 0xb8)) &&
            !(b[0] == 0x20 && b[1] == 0x02)
    }

    fun parseSoap(xml: String, soapAction: String?): Action {
        require(xml.length in 1..MAX_SOAP_BYTES && xml.toByteArray(Charsets.UTF_8).size <= MAX_SOAP_BYTES)
        val doc = parseXml(xml)
        val envelope = doc.documentElement
        require(envelope.localName == "Envelope" && envelope.namespaceURI == SOAP)
        val children = envelope.childElements()
        require(children.all { it.namespaceURI == SOAP && it.localName in setOf("Header", "Body") } &&
            children.count { it.localName == "Header" } <= 1)
        val body = children.single { it.localName == "Body" }
        val request = body.childElements().single()
        val service = request.namespaceURI
        require(service in services.keys)
        val name = request.localName
        require(xmlName.matches(name))
        val header = requireNotNull(soapAction).trim().removeSurrounding("\"")
        require(header == "$service#$name") { "SOAPAction 与服务不匹配" }
        val arguments = linkedMapOf<String, String>()
        for (arg in request.childElements()) {
            require(xmlName.matches(arg.localName) && (arg.namespaceURI.isNullOrEmpty() || arg.namespaceURI == service) &&
                arg.childElements().isEmpty() && !arguments.containsKey(arg.localName))
            arguments[arg.localName] = arg.textContent
        }
        return Action(name, arguments, service)
    }

    /** Android's JAXP provider does not implement every desktop feature/attribute. Security does not depend on them. */
    internal fun parseXml(xml: String): org.w3c.dom.Document {
        require(xml.length <= MAX_SOAP_BYTES && !Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml)) {
            "不允许 DTD 或实体声明"
        }
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        fun optional(setting: () -> Unit) {
            try { setting() } catch (_: javax.xml.parsers.ParserConfigurationException) {
            } catch (_: IllegalArgumentException) {
            } catch (_: UnsupportedOperationException) {
            } catch (_: AbstractMethodError) { }
        }
        optional { factory.setFeature("http://javax.xml.XMLConstants/feature/secure-processing", true) }
        optional { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        optional { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        optional { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        optional { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        optional { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
        optional { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "") }
        optional { factory.isXIncludeAware = false }
        optional { factory.isExpandEntityReferences = false }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> throw SAXException("External entities are forbidden") }
        builder.setErrorHandler(object : DefaultHandler() {
            override fun error(e: SAXParseException) { throw e }
            override fun fatalError(e: SAXParseException) { throw e }
        })
        return try { builder.parse(InputSource(StringReader(xml))) }
        catch (_: SAXException) { throw IllegalArgumentException("UPnP XML 格式无效") }
    }

    private data class Arg(val name: String, val variable: String, val output: Boolean = false)
    private data class Spec(val name: String, val args: List<Arg>)
    private data class State(val name: String, val type: String = "string", val default: String? = null)
    private fun input(name: String, variable: String = name) = Arg(name, variable)
    private fun output(name: String, variable: String = name) = Arg(name, variable, true)
    private fun spec(name: String, vararg args: Arg) = Spec(name, args.toList())
    private val instance = input("InstanceID", "A_ARG_TYPE_InstanceID")
    private val channel = input("Channel", "A_ARG_TYPE_Channel")
    private val services = linkedMapOf(
        AV_TRANSPORT to listOf(
            spec("SetAVTransportURI", instance, input("CurrentURI", "AVTransportURI"), input("CurrentURIMetaData", "AVTransportURIMetaData")),
            spec("Play", instance, input("Speed", "TransportPlaySpeed")), spec("Pause", instance), spec("Stop", instance),
            spec("Seek", instance, input("Unit", "A_ARG_TYPE_SeekMode"), input("Target", "A_ARG_TYPE_SeekTarget")),
            spec("GetTransportInfo", instance, output("CurrentTransportState", "TransportState"), output("CurrentTransportStatus", "TransportStatus"), output("CurrentSpeed", "TransportPlaySpeed")),
            spec("GetPositionInfo", instance, output("Track", "CurrentTrack"), output("TrackDuration", "CurrentTrackDuration"), output("TrackMetaData", "CurrentTrackMetaData"), output("TrackURI", "CurrentTrackURI"), output("RelTime", "RelativeTimePosition"), output("AbsTime", "AbsoluteTimePosition"), output("RelCount", "RelativeCounterPosition"), output("AbsCount", "AbsoluteCounterPosition")),
            spec("GetMediaInfo", instance, output("NrTracks", "NumberOfTracks"), output("MediaDuration", "CurrentMediaDuration"), output("CurrentURI", "AVTransportURI"), output("CurrentURIMetaData", "AVTransportURIMetaData"), output("NextURI", "NextAVTransportURI"), output("NextURIMetaData", "NextAVTransportURIMetaData"), output("PlayMedium", "PlaybackStorageMedium"), output("RecordMedium", "RecordStorageMedium"), output("WriteStatus", "RecordMediumWriteStatus")),
            spec("GetDeviceCapabilities", instance, output("PlayMedia", "PossiblePlaybackStorageMedia"), output("RecMedia", "PossibleRecordStorageMedia"), output("RecQualityModes", "PossibleRecordQualityModes")),
            spec("GetTransportSettings", instance, output("PlayMode", "CurrentPlayMode"), output("RecQualityMode", "CurrentRecordQualityMode")),
            spec("GetCurrentTransportActions", instance, output("Actions", "CurrentTransportActions"))
        ),
        CONNECTION_MANAGER to listOf(
            spec("GetProtocolInfo", output("Source", "SourceProtocolInfo"), output("Sink", "SinkProtocolInfo")),
            spec("GetCurrentConnectionIDs", output("ConnectionIDs", "CurrentConnectionIDs")),
            spec("GetCurrentConnectionInfo", input("ConnectionID", "A_ARG_TYPE_ConnectionID"), output("RcsID", "A_ARG_TYPE_RcsID"), output("AVTransportID", "A_ARG_TYPE_AVTransportID"), output("ProtocolInfo", "A_ARG_TYPE_ProtocolInfo"), output("PeerConnectionManager", "A_ARG_TYPE_ConnectionManager"), output("PeerConnectionID", "A_ARG_TYPE_ConnectionID"), output("Direction", "A_ARG_TYPE_Direction"), output("Status", "A_ARG_TYPE_ConnectionStatus"))
        ),
        RENDERING_CONTROL to listOf(
            spec("ListPresets", instance, output("CurrentPresetNameList", "PresetNameList")),
            spec("GetMute", instance, channel, output("CurrentMute", "Mute")),
            spec("GetVolume", instance, channel, output("CurrentVolume", "Volume"))
        )
    )
    private val stateTypes = mapOf(
        "A_ARG_TYPE_InstanceID" to "ui4", "CurrentTrack" to "ui4", "NumberOfTracks" to "ui4",
        "RelativeCounterPosition" to "i4", "AbsoluteCounterPosition" to "i4", "Mute" to "boolean", "Volume" to "ui2",
        "A_ARG_TYPE_ConnectionID" to "i4", "A_ARG_TYPE_RcsID" to "i4", "A_ARG_TYPE_AVTransportID" to "i4"
    )
    internal fun inputs(service: String, action: String): Set<String>? = services[service]?.find { it.name == action }
        ?.args?.filterNot { it.output }?.map { it.name }?.toSet()

    fun deviceDescription(description: Description): String {
        require(description.port in 1..65535)
        val serviceList = services.keys.joinToString("") { service ->
            val type = service.substringAfter(":service:").substringBefore(':')
            val path = type.lowercase(Locale.ROOT)
            "<service><serviceType>$service</serviceType><serviceId>urn:upnp-org:serviceId:$type</serviceId>" +
                "<SCPDURL>/upnp/$path.xml</SCPDURL><controlURL>/upnp/control/$path</controlURL>" +
                "<eventSubURL>/upnp/event/$path</eventSubURL></service>"
        }
        return """<?xml version="1.0" encoding="UTF-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion>
<URLBase>${escape(description.baseUrl)}/</URLBase><device><deviceType>$DEVICE</deviceType><friendlyName>${escape(description.name.take(48).ifBlank { "视频播放室" })}</friendlyName>
<manufacturer>视频播放室</manufacturer><modelName>视频播放室 Android</modelName><UDN>${escape(description.uuid)}</UDN>
<serviceList>$serviceList</serviceList><presentationURL>${escape(description.baseUrl)}/</presentationURL></device></root>"""
    }

    fun serviceDescription(service: String): String {
        val actions = requireNotNull(services[service]) { "Unknown UPnP service" }
        val actionList = actions.joinToString("") { action ->
            "<action><name>${action.name}</name>" + if (action.args.isEmpty()) "</action>" else
                "<argumentList>" + action.args.joinToString("") { arg ->
                    "<argument><name>${arg.name}</name><direction>${if (arg.output) "out" else "in"}</direction>" +
                        "<relatedStateVariable>${arg.variable}</relatedStateVariable></argument>"
                } + "</argumentList></action>"
        }
        val states = actions.flatMap { it.args }.map { it.variable }.distinct().joinToString("") { name ->
            val state = State(name, stateTypes[name] ?: "string", when (name) {
                "TransportPlaySpeed" -> "1"; "Mute" -> "0"; "Volume" -> "100"; else -> null
            })
            "<stateVariable sendEvents=\"no\"><name>${state.name}</name><dataType>${state.type}</dataType>" +
                state.default?.let { "<defaultValue>$it</defaultValue>" }.orEmpty() + "</stateVariable>"
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">" +
            "<specVersion><major>1</major><minor>0</minor></specVersion><actionList>$actionList</actionList>" +
            "<serviceStateTable>$states</serviceStateTable></scpd>"
    }

    fun soapResponse(service: String, action: String, values: Map<String, String>): String {
        require(service in services.keys && xmlName.matches(action) && values.keys.all(xmlName::matches))
        val fields = values.entries.joinToString("") { (name, value) -> "<$name>${escape(value)}</$name>" }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"$SOAP\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:${action}Response xmlns:u=\"$service\">$fields</u:${action}Response></s:Body></s:Envelope>"
    }

    fun soapFault(code: Int = 401, description: String = "Invalid Action"): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"$SOAP\"><s:Body><s:Fault>" +
            "<faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">" +
            "<errorCode>$code</errorCode><errorDescription>${escape(description)}</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>"

    fun escape(value: String): String = buildString(value.length) {
        var index = 0
        while (index < value.length) {
            val cp = value.codePointAt(index)
            index += Character.charCount(cp)
            when (cp) {
                38 -> append("&amp;"); 60 -> append("&lt;"); 62 -> append("&gt;"); 34 -> append("&quot;"); 39 -> append("&apos;")
                else -> if (cp in 0x20..0xd7ff || cp in 0xe000..0xfffd || cp in 0x10000..0x10ffff || cp in setOf(9, 10, 13)) appendCodePoint(cp)
            }
        }
    }

    private fun Element.childElements(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
}
