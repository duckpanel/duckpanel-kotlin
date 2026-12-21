package io.duckpanel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

internal fun wireEvent(
    event: String,
    time: Long,
    distinctId: String,
    props: JsonObject,
    ttlDays: Int? = null,
): JsonObject =
    buildJsonObject {
        put("event", event)
        put("time", time)
        put("distinct_id", distinctId)
        put("props", props)
        if (ttlDays != null) put("ttl_days", ttlDays)
    }

internal fun wireBatch(
    id: UUID,
    events: List<JsonObject>,
    dropped: Int = 0,
): JsonObject =
    buildJsonObject {
        put("batch_id", id.toString())
        putJsonObject("sdk") {
            put("name", SDK_NAME)
            put("version", SDK_VERSION)
            if (dropped > 0) put("dropped", dropped)
        }
        put("events", JsonArray(events))
    }
