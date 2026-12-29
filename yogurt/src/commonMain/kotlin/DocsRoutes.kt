package org.ntqqrev.yogurt

import io.ktor.server.http.content.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

internal fun Route.docsRoutes() {
    get("/docs") {
        call.respondRedirect("/docs/index.html")
    }
    staticResources("/docs", "swagger")
}
