package blbl.cat3399.core.remote

/** Handles commands that need a page-level action instead of a key event. */
interface RemoteCommandHost {
    fun handleRemoteKey(keyCode: Int): Boolean

    fun handleRemoteText(text: String): Boolean

    fun handleRemoteSubmit(): Boolean

    fun handleRemoteHome(): Boolean
}
