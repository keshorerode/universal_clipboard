package com.kesho.linksync.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.EncodeDefault


/**
 * Standard JSON-RPC 2.0 Request payload.
 * We use `JsonElement` for params to allow flexible nested objects depending on the method.
 *
 * BUG-M3 PROTOCOL NOTE: All length-prefixed frames use 4-byte BIG-ENDIAN (network byte order).
 * - Android: `DataInputStream.readInt()` / `DataOutputStream.writeInt()` = Big-Endian
 * - Windows: `tokio::io::AsyncReadExt::read_u32()` / `write_u32()` = Big-Endian
 * Both sides are compatible. Do NOT switch to little-endian readers without updating both.
 */

@OptIn(ExperimentalSerializationApi::class)

@Serializable
data class JsonRpcRequest(
    @EncodeDefault val jsonrpc: String = "2.0",
    val method: String,
    val params: JsonElement? = null,
    val id: String? = null // We use String to support dynamic UUIDs, nulls allow fallback empty IDs
)

/**
 * The specific payload inside the `.params` block when sending `linksync.ping`.
 */
@Serializable
data class PingParams(
    val device_id: String,
    val device_name: String,
    // 🐛 BUG 4 FIX: Use strictly typed Int instead of String for safer backward-compatibility logic
    val protocol_version: Int
)

/**
 * Standard JSON-RPC 2.0 Response payload.
 * Supports both success results (`PongResult`) and fallback `JsonRpcError` objects.
 */
@Serializable
data class JsonRpcResponse<T>(
    val jsonrpc: String = "2.0",
    val result: T? = null,
    val error: JsonRpcError? = null,
    val id: String? = null
)

/**
 * The expected successful result payload from the Windows Server.
 */
@Serializable
data class PongResult(
    val status: String,
    val device_id: String,
    val device_name: String,
    val protocol_version: Int
)

@Serializable
data class PairInitParams(
    val device_id: String,
    val device_name: String,
    val public_key: String, // Android's Ed25519 PK (Hex)
    val x_public_key: String, // Android's X25519 PK (Hex)
    val pairing_token: String
)

@Serializable
data class PairResponseResult(
    val status: String, // "linksync.pair_success"
    val public_key: String, // Windows' Ed25519 PK (Hex)
    val x_public_key: String, // Windows' X25519 PK (Hex)
    val device_id: String,
    val device_name: String
)

@Serializable
data class HeartbeatParams(
    val device_id: String,
    val timestamp: Long
)

/**
 * The standard error format if the Windows sever rejects our request.
 */
@Serializable
data class JsonRpcError(
    val code: Int,
    val message: String
)

@Serializable
data class ClipboardUpdateParams(
    val content: String,
    val mime: String,
    val hash: String,
    val timestamp: Long,
    val origin_device: String
)
