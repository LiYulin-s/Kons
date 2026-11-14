package uk.yurin.kons.portal.request

/** Frontend-authenticated identity; parentWindow is a presentation hint, not a credential. */
data class PortalIdentity(
    val handle: String,
    val appId: String,
    val parentWindow: String = "",
    val sessionHandle: String? = null,
)
