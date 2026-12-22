package dev.orb.app

internal object QaLaunch {
    const val ALIAS = "dev.orb.app.QaLaunchActivity"

    fun isAllowed(componentClassName: String?): Boolean = componentClassName == ALIAS
}
