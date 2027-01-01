package eu.kanade.tachiyomi.source.model

/** Stands in for `android.net.Uri`, which the desktop does not have. Nothing creates one. */
actual abstract class PageUri private constructor() {
    actual abstract override fun toString(): String
}
