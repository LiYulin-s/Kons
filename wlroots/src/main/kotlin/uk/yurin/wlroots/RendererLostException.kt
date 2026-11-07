package uk.yurin.wlroots

/** The renderer can no longer be used; retained rendering resources must be abandoned. */
class RendererLostException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
