package io.github.strongsand.lshell

/** A notification Intent is a one-time request, not a permanent destination. */
internal object AppLaunchNavigation {
    const val REPORT_END = "requested_report_end"
    const val SESSION_ID = "requested_traffic_session_id"
    const val REQUEST_ID = "destination_request_id"
    const val BEACON_HOST_PAGE = "requested_beacon_host_page"
    const val ROUTE_EXTRA = "route"
    const val ROUTE_BEACON_HOST = "beacon_host"
    /** Explicit request for Home, unlike a plain launch that must keep the current screen. */
    const val ROUTE_HOME = "orbit_home"

    fun resolveTabExtra(openTab: String?, route: String?): String? = when {
        !openTab.isNullOrBlank() -> openTab
        route == ROUTE_BEACON_HOST -> ROUTE_BEACON_HOST
        else -> null
    }

    fun isBeaconHostRequest(tab: String?): Boolean = tab == ROUTE_BEACON_HOST

    fun destination(tab: String?, requestId: Int, handledRequestId: Int?): MainTab? {
        if (requestId == handledRequestId) return null
        if (tab == ROUTE_BEACON_HOST) return MainTab.BEACON
        if (tab == ROUTE_HOME) return MainTab.HOME
        return MainTab.entries.firstOrNull { it.name == tab && it != MainTab.HOME }
    }
}
