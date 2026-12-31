package io.github.gamesbyian.chunks.model

/** Explicit scheduling source; simply opening transfer details cannot create a request. */
enum class MediaLookupOrigin { USER_REQUEST, CONSENTED_BACKGROUND_ENRICHMENT }
