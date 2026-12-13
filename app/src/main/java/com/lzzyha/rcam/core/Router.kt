package com.lzzyha.rcam.core

import java.util.Locale

/** Segment based router: patterns look like `/api/v1/media/:id/file`. */
class Router {

    private data class Route(
        val method: String,
        val segments: List<String>,
        val handler: (HttpRequest, Map<String, String>) -> HttpResponse,
    )

    private val routes = ArrayList<Route>()

    fun on(method: String, pattern: String, handler: (HttpRequest, Map<String, String>) -> HttpResponse) {
        routes.add(Route(method.uppercase(Locale.US), split(pattern), handler))
    }

    fun get(pattern: String, handler: (HttpRequest, Map<String, String>) -> HttpResponse) = on("GET", pattern, handler)

    fun post(pattern: String, handler: (HttpRequest, Map<String, String>) -> HttpResponse) = on("POST", pattern, handler)

    fun put(pattern: String, handler: (HttpRequest, Map<String, String>) -> HttpResponse) = on("PUT", pattern, handler)

    fun delete(pattern: String, handler: (HttpRequest, Map<String, String>) -> HttpResponse) = on("DELETE", pattern, handler)

    fun dispatch(request: HttpRequest): HttpResponse {
        val actual = split(request.path)
        var pathMatched = false
        for (route in routes) {
            if (route.segments.size != actual.size) continue
            val params = LinkedHashMap<String, String>()
            var matched = true
            for (i in route.segments.indices) {
                val expected = route.segments[i]
                if (expected.startsWith(":")) {
                    params[expected.substring(1)] = actual[i]
                } else if (!expected.equals(actual[i], ignoreCase = true)) {
                    matched = false
                    break
                }
            }
            if (!matched) continue
            pathMatched = true
            if (route.method == request.method || (request.method == "HEAD" && route.method == "GET")) {
                return route.handler(request, params)
            }
        }
        return if (pathMatched) {
            HttpResponse.error(405, "method_not_allowed", "${request.method} is not allowed on ${request.path}")
        } else {
            HttpResponse.error(404, "not_found", "no handler for ${request.path}")
        }
    }

    private fun split(path: String): List<String> =
        path.trim('/').split('/').filter { it.isNotEmpty() }
}