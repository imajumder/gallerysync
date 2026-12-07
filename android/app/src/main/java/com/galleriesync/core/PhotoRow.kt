package com.galleriesync.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The row a producer creates before it uploads any bytes (§5.1, I5). `state`
 * is omitted on purpose: the column defaults to `pending`, and sending it
 * would let a client claim otherwise.
 */
@Serializable
data class NewPhoto(
    @SerialName("content_hash") val contentHash: String,
    @SerialName("byte_size") val byteSize: Long,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("object_key") val objectKey: String,
    @SerialName("original_filename") val originalFilename: String?,
    @SerialName("captured_at") val capturedAt: String?,
    @SerialName("device_id") val deviceId: String,
)

/** A row as PostgREST returns it. Only the fields the clients actually read. */
@Serializable
data class PhotoRow(
    val id: String,
    @SerialName("content_hash") val contentHash: String,
    @SerialName("byte_size") val byteSize: Long,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("object_key") val objectKey: String,
    @SerialName("original_filename") val originalFilename: String? = null,
    @SerialName("captured_at") val capturedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    val state: String,
)
