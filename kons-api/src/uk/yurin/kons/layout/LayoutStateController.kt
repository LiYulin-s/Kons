package uk.yurin.kons.layout

/** Runtime layout state bound to the workspace that owns a command. */
interface LayoutStateController<S> {
    val state: S
    fun updateState(next: S)
    fun transformState(transform: (S) -> S) = updateState(transform(state))
}
