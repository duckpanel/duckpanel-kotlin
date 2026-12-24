package io.duckpanel.android

internal class NativeCrashes(
    private val warn: (String) -> Unit,
    private val load: () -> Unit = { System.loadLibrary("duckpanel") },
) {
    private var unavailable = false
    private var installed = false

    @Synchronized fun install(path: String): Boolean {
        if (unavailable || installed) return installed
        installed =
            runCatching {
                load()
                nativeInstall(path)
            }.getOrElse {
                unavailable = true
                runCatching { warn("duckpanel: native crash capture unavailable") }.getOrElse { Unit }
                false
            }
        return installed
    }

    @Synchronized fun setContext(bytes: ByteArray) {
        if (installed) runCatching { nativeSetContext(bytes) }.getOrElse { Unit }
    }

    @Synchronized fun uninstall() {
        if (installed) runCatching { nativeUninstall() }.getOrElse { Unit }
        installed = false
    }

    private external fun nativeInstall(path: String): Boolean

    private external fun nativeSetContext(bytes: ByteArray)

    private external fun nativeUninstall()
}
