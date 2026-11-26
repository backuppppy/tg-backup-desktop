package org.tgbackup.desktop.server

import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import org.tgbackup.desktop.DesktopApp

/**
 * The update banner: `POST /api/update/snooze` ("אחר כך") and `POST /api/update/install` ("עדכן עכשיו", the PC
 * only: the download and the installer run in the background, [org.tgbackup.desktop.Updates] reports through the
 * `update` event, and the program ends once the installer started). The page asks first when work runs.
 */
fun Route.updateRoutes(app: DesktopApp) {
    post("/api/update/snooze") {
        command { app.updates.snooze() }
    }

    post("/api/update/install") {
        command {
            call.requireLocal()
            app.installUpdate()
        }
    }
}
