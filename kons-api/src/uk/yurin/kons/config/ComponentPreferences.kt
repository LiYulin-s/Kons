package uk.yurin.kons.config

/** A host-owned preference value shared by a component's views and commands. */
interface ComponentPreferences<C> {
    val value: C
    fun update(transform: (C) -> C)
}
