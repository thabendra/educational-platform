package sparta.events

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** events.yaml cannot become Java; the message lists every problem found. */
class EventContractException(message: String) : RuntimeException(message)

/** A topic (SNS, one per sender), a listener's queue (SQS, subscribed to a topic) or a work queue (SQS, no envelope). */
enum class ChannelKind { TOPIC, QUEUE, WORK_QUEUE }

data class Channel(val key: String, val address: String, val kind: ChannelKind, val title: String?) {
    /** sparta-notification--video-events -> NOTIFICATION_VIDEO_EVENTS, sparta-jobs -> JOBS */
    val constant: String
        get() = address.removePrefix("sparta-").replace("--", "_").replace('-', '_').uppercase()
}

/** The Java type of one payload field. */
sealed interface FieldType {
    /** UUID, Instant, String, long, double or boolean; [primitive] is the unboxed name, null when there is none. */
    data class Scalar(val boxed: String, val primitive: String?) : FieldType
    /** A string with an enum: a nested Java enum with the values and UNKNOWN. */
    data class Enumeration(val name: String, val values: List<String>) : FieldType
    data class ListOf(val item: FieldType) : FieldType
}

/**
 * One payload field. [required]: in the schema's required list. [nullable]: the schema allows null.
 * A required, not nullable number or boolean becomes a Java primitive; everything else may be null.
 */
data class Field(val name: String, val type: FieldType, val required: Boolean, val nullable: Boolean, val description: String?)

/**
 * One message of components.messages: an event (inside the Envelope, sent to its sender's topic) or a work-queue
 * message (its own body, sent to one queue).
 */
data class Message(
    val key: String,
    val type: String,
    val schemaVersion: Int,
    val enveloped: Boolean,
    val channel: Channel,
    val summary: String?,
    val fields: List<Field>,
) {
    /** video.upload_auto_deleted -> VideoUploadAutoDeleted, video.published.v2 -> VideoPublishedV2 */
    val recordName: String
        get() = type.split('.', '_').joinToString("") { part -> part.replaceFirstChar { it.uppercase() } }

    /** video.upload_auto_deleted -> VIDEO_UPLOAD_AUTO_DELETED */
    val constant: String
        get() = type.replace('.', '_').uppercase()
}

data class EventCatalogue(val channels: List<Channel>, val messages: List<Message>)

/**
 * Reads contracts/asyncapi/events.yaml (CON-01) into channels and messages, checking what the generated Java
 * relies on: type names, one sender topic per event, a schemaVersion const, field names and types it knows.
 */
object EventContract {

    private val EVENT_TYPE = Regex("[a-z]+\\.[a-z]+(_[a-z]+)*(\\.v[0-9]+)?")
    private val FIELD_NAME = Regex("[a-z][A-Za-z0-9]*")
    private const val ENVELOPE_REF = "#/components/schemas/Envelope"
    private const val MESSAGE_REF = "#/components/messages/"
    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue",
        "default", "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if",
        "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "package", "private",
        "protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
        "throw", "throws", "transient", "try", "void", "volatile", "while", "record", "var", "yield", "sealed",
        "permits", "true", "false", "null",
    )

    fun parse(yamlText: String): EventCatalogue {
        val options = LoaderOptions().apply { maxAliasesForCollections = 10_000 }   // events.yaml shares schemas by anchor
        val root = Yaml(SafeConstructor(options)).load<Any?>(yamlText) as? Map<*, *>
            ?: throw EventContractException("the file is not a YAML map")
        val problems = mutableListOf<String>()

        val channelMaps = root["channels"] as? Map<*, *> ?: throw EventContractException("it has no 'channels' map")
        val channels = channelMaps.map { (key, value) -> channel(key.toString(), value as? Map<*, *> ?: emptyMap<Any, Any>()) }
        channels.groupBy { it.constant }.filterValues { it.size > 1 }.forEach { (constant, same) ->
            problems += "channels ${same.joinToString { it.address }}: the same Java name $constant"
        }
        val listedIn = channelMaps.entries.associate { (key, value) ->
            key.toString() to (((value as? Map<*, *>)?.get("messages") as? Map<*, *>)?.values.orEmpty()
                .mapNotNull { ((it as? Map<*, *>)?.get("\$ref") as? String)?.removePrefix(MESSAGE_REF) })
        }

        val components = root["components"] as? Map<*, *>
        val messageMaps = components?.get("messages") as? Map<*, *>
        if (messageMaps.isNullOrEmpty()) throw EventContractException("it has no 'components.messages'")
        val messages = messageMaps.mapNotNull { (key, value) ->
            message(key.toString(), value as? Map<*, *>, channels, listedIn, problems)
        }
        messages.groupBy { it.type }.filterValues { it.size > 1 }.keys.forEach { problems += "$it: defined twice" }

        if (problems.isNotEmpty()) throw EventContractException(problems.joinToString("\n  ", prefix = "\n  "))
        return EventCatalogue(channels, messages)
    }

    private fun channel(key: String, map: Map<*, *>): Channel {
        val bindings = map["bindings"] as? Map<*, *>
        val kind = when {
            bindings?.containsKey("sns") == true -> ChannelKind.TOPIC
            map.containsKey("x-subscription") -> ChannelKind.QUEUE
            else -> ChannelKind.WORK_QUEUE
        }
        val address = map["address"] as? String ?: throw EventContractException("channel $key has no address")
        return Channel(key, address, kind, map["title"] as? String)
    }

    private fun message(
        key: String, map: Map<*, *>?, channels: List<Channel>, listedIn: Map<String, List<String>>,
        problems: MutableList<String>,
    ): Message? {
        val type = map?.get("name") as? String
        if (type == null) {
            problems += "message $key: has no name (the type, e.g. video.published)"
            return null
        }
        val before = problems.size
        if (!EVENT_TYPE.matches(type)) problems += "$type: a type is <sender>.<thing>_<past tense> in lower case"
        val payload = map["payload"] as? Map<*, *> ?: emptyMap<Any, Any>()
        val parts = payload["allOf"] as? List<*>
        val enveloped = parts?.any { (it as? Map<*, *>)?.get("\$ref") == ENVELOPE_REF } == true

        val schema: Map<*, *>?
        var schemaVersion = 1      // a work-queue message has no envelope and no schemaVersion; its attribute is 1
        if (enveloped) {
            val own = parts!!.firstNotNullOfOrNull { (it as? Map<*, *>)?.get("properties") as? Map<*, *> }
            val version = (own?.get("schemaVersion") as? Map<*, *>)?.get("const")
            if (version !is Int || version < 1) problems += "$type: properties.schemaVersion needs a const of 1 or more"
            else schemaVersion = version
            schema = own?.get("payload") as? Map<*, *>
        } else {
            schema = payload
        }
        if (schema == null || schema["properties"] !is Map<*, *>) {
            problems += "$type: the payload has no properties"
            return null
        }

        val wanted = if (enveloped) ChannelKind.TOPIC else ChannelKind.WORK_QUEUE
        val homes = channels.filter { it.kind == wanted && key in listedIn[it.key].orEmpty() }
        if (homes.size != 1) {
            problems += "$type: must be listed in exactly one ${wanted.name.lowercase().replace('_', ' ')} (is in ${homes.size})"
        } else if (enveloped && homes[0].address != "sparta-${type.substringBefore('.')}-events") {
            problems += "$type: the first part of the type names its sender's topic, but it is on ${homes[0].address}"
        }

        val fields = fields(type, schema, problems)
        if (problems.size > before) return null
        return Message(key, type, schemaVersion, enveloped, homes[0], map["summary"] as? String, fields)
    }

    private fun fields(type: String, schema: Map<*, *>, problems: MutableList<String>): List<Field> {
        val required = (schema["required"] as? List<*>).orEmpty().map { it.toString() }.toSet()
        val properties = schema["properties"] as Map<*, *>
        (required - properties.keys.map { it.toString() }.toSet()).forEach { problems += "$type.$it: required but not a property" }
        return properties.mapNotNull { (k, v) ->
            val name = k.toString()
            if (!FIELD_NAME.matches(name) || name in JAVA_KEYWORDS) {
                problems += "$type.$name: a field name is lowerCamelCase and not a Java keyword"
                return@mapNotNull null
            }
            val field = v as? Map<*, *> ?: emptyMap<Any, Any>()
            val (base, nullable) = baseType(field["type"])
            val javaType = javaType("$type.$name", name, base, field, problems) ?: return@mapNotNull null
            Field(name, javaType, name in required, nullable, field["description"] as? String)
        }
    }

    /** type: string, or type: [string, 'null'] -> (string, nullable) */
    private fun baseType(type: Any?): Pair<String?, Boolean> = when (type) {
        is String -> type to false
        is List<*> -> type.map { it.toString() }.let { types -> types.firstOrNull { it != "null" } to ("null" in types) }
        else -> null to false
    }

    private fun javaType(where: String, name: String, base: String?, field: Map<*, *>, problems: MutableList<String>): FieldType? {
        val enumValues = field["enum"] as? List<*>
        return when (base) {
            "string" -> when {
                enumValues != null -> {
                    val values = enumValues.filterNotNull().map { it.toString() }
                    if (values.isEmpty() || "UNKNOWN" in values.map(::enumConstant)) {
                        problems += "$where: an enum needs values, and UNKNOWN is kept for values newer than the code"
                        null
                    } else FieldType.Enumeration(name.replaceFirstChar { it.uppercase() }, values)
                }
                field["format"] == "uuid" -> FieldType.Scalar("UUID", null)
                field["format"] == "date-time" -> FieldType.Scalar("Instant", null)
                else -> FieldType.Scalar("String", null)
            }
            "integer" -> FieldType.Scalar("Long", "long")
            "number" -> FieldType.Scalar("Double", "double")
            "boolean" -> FieldType.Scalar("Boolean", "boolean")
            "array" -> {
                val items = field["items"] as? Map<*, *>
                val (itemBase, _) = baseType(items?.get("type"))
                if (items == null || itemBase == null || itemBase == "array") {
                    problems += "$where: an array needs items of a single, non-array type"
                    null
                } else javaType(where, name, itemBase, items, problems)?.let { FieldType.ListOf(it) }
            }
            else -> {
                problems += "$where: type ${base ?: "missing"} cannot become Java (string, integer, number, boolean or array)"
                null
            }
        }
    }

    /** An enum value as a Java constant: not-mp4 -> NOT_MP4, 1080p -> _1080P */
    fun enumConstant(value: String): String {
        val name = value.uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_')
        return if (name.isEmpty() || name[0].isDigit()) "_$name" else name
    }
}
