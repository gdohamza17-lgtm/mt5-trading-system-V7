package com.trading.engine1.codec

/**
 * Owner: Engine 1 codec — numeric payload type IDs used to dispatch decoded
 * ProtoMessage envelopes. Every value below was copied LITERALLY from the
 * official .proto enum definitions (ProtoOAPayloadType in
 * OpenApiModelMessages.proto, ProtoPayloadType in
 * OpenApiCommonModelMessages.proto) — not guessed, not inferred from a
 * generated class we haven't inspected.
 */
object ProtoOAPayloadTypes {
    const val APPLICATION_AUTH_REQ = 2100
    const val APPLICATION_AUTH_RES = 2101
    const val ACCOUNT_AUTH_REQ = 2102
    const val ACCOUNT_AUTH_RES = 2103
    const val SYMBOLS_LIST_REQ = 2114
    const val SYMBOLS_LIST_RES = 2115
    const val SUBSCRIBE_SPOTS_REQ = 2127
    const val SUBSCRIBE_SPOTS_RES = 2128
    const val SPOT_EVENT = 2131
    const val GET_ACCOUNTS_BY_ACCESS_TOKEN_REQ = 2149
    const val GET_ACCOUNTS_BY_ACCESS_TOKEN_RES = 2150
    const val DEPTH_EVENT = 2155
    const val SUBSCRIBE_DEPTH_QUOTES_REQ = 2156
    const val SUBSCRIBE_DEPTH_QUOTES_RES = 2157
    const val REFRESH_TOKEN_REQ = 2173
    const val REFRESH_TOKEN_RES = 2174
}

/** From the "common" enum (ProtoPayloadType in OpenApiCommonModelMessages.proto). */
object ProtoCommonPayloadTypes {
    const val PROTO_MESSAGE = 5
    const val ERROR_RES = 50
    const val HEARTBEAT_EVENT = 51
}
