package uk.yurin.kons.portal.appchooser

/** The original frontend choice ID is the identity returned on approval. */
data class PortalApplicationChoice(val id: String, val name: String, val icon: String?)

data class AppChooserParameters(
    val modal: Boolean = true,
    val lastChoice: String? = null,
    val contentType: String? = null,
    val uri: String? = null,
    val filename: String? = null,
    val activationToken: String? = null,
)

/** Missing metadata remains a visible, disabled candidate instead of a fabricated application. */
data class PortalAppChooserCandidate(val id: String, val application: PortalApplicationChoice?) {
    val available: Boolean get() = application != null
}

data class PortalAppChooserSnapshot(
    val candidates: List<PortalAppChooserCandidate> = emptyList(),
    val selectedId: String? = null,
    val loading: Boolean = false,
    val errorMessage: String? = null,
) {
    val canConfirm: Boolean
        get() = !loading && selectedId != null && candidates.any { it.id == selectedId && it.available }
}
