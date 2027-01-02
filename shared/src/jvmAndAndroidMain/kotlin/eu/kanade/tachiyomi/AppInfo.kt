package eu.kanade.tachiyomi

/** What extensions may ask about the app they run in. Some name it in the requests they make. */
object AppInfo {
    fun getVersionCode(): Int = 1
    fun getVersionName(): String = "Renkan"
    fun getSupportedImageMimeTypes(): List<String> = listOf("image/jpeg", "image/png", "image/webp")
}
