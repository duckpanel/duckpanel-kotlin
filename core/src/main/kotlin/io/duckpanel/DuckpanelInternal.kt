package io.duckpanel

/** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
@RequiresOptIn(
    message = "Duckpanel's own measuring hooks. Not public API; may change in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
annotation class DuckpanelInternal
