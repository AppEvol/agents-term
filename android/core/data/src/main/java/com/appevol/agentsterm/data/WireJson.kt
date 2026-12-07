package com.appevol.agentsterm.data

import com.squareup.moshi.Moshi

val AgentsTermMoshi: Moshi = Moshi.Builder().addWireModelAdapters().build()

inline fun <reified T> decodeAgentsTermJson(raw: String): T {
    val adapter = AgentsTermMoshi.adapter(T::class.java)
    return adapter.lenient().fromJson(raw)
        ?: throw IllegalArgumentException("Unable to decode ${T::class.java.simpleName} from JSON")
}

@PublishedApi
internal fun <E> encodeAgentsTermWithClass(clazz: Class<E>, value: Any?): String =
    AgentsTermMoshi.adapter(clazz).toJson(clazz.cast(value))

inline fun <reified T> encodeAgentsTermJson(value: T): String {
    val envelopeClass = wireEnvelopeClassFor(value)
    if (envelopeClass != null) {
        return encodeAgentsTermWithClass(envelopeClass, value)
    }
    return AgentsTermMoshi.adapter(T::class.java).toJson(value)
}

fun decodeWsServerEvent(raw: String): WsServerEvent = decodeAgentsTermJson(raw)

fun decodePtyServerControl(raw: String): PtyServerControl = decodeAgentsTermJson(raw)
