package com.gfbrowser.core

/** An error that maps 1:1 to a JSON API response: `{ "error": code, "reason": ..., "detail": ... }`. */
class ApiError(
    val status: Int,
    val error: String,
    val detail: String,
    val reason: String? = null,
    val retryAfterSeconds: Int? = null,
) : Exception(detail) {
    fun toJsonObject(): String {
        val out = Json.obj("error" to error, "detail" to detail)
        if (reason != null) out.put("reason", reason)
        if (retryAfterSeconds != null) out.put("retry_after", retryAfterSeconds)
        return out.toString()
    }

    companion object {
        fun badRequest(detail: String) = ApiError(400, "bad_request", detail)
        fun unauthorized(detail: String = "A valid bearer token is required.") =
            ApiError(401, "unauthorized", detail)
        fun forbidden(detail: String, reason: String = "forbidden") =
            ApiError(403, "forbidden", detail, reason)
        fun notFound(detail: String, reason: String = "not_found") =
            ApiError(404, "not_found", detail, reason)
        fun methodNotAllowed() = ApiError(405, "method_not_allowed", "Method not allowed.")
        fun payloadTooLarge(detail: String) = ApiError(413, "payload_too_large", detail)
        fun tooManyRequests(detail: String, reason: String, retryAfter: Int) =
            ApiError(429, "rate_limited", detail, reason, retryAfter)
        fun intervention(detail: String = "Manual intervention required. Solve the challenge in the browser, then POST /v1/profiles/default/tabs/main/clear-intervention.") =
            ApiError(429, "rate_limited", detail, "manual_intervention", 5)
        fun paused() = ApiError(423, "paused", "GF is paused by the user. Resume from the GF Activity panel.", "paused_by_user")
        fun upstream(detail: String) = ApiError(502, "upstream_error", detail)
        fun unavailable(detail: String) = ApiError(503, "unavailable", detail)
    }
}
