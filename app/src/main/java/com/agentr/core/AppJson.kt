package com.agentr.core

import kotlinx.serialization.json.Json

/** Shared JSON configuration for persistence and wire formats. */
val AppJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    isLenient = true
    allowStructuredMapKeys = true
}
