package eu.kanade.tachiyomi.source.model

// Android loads these types with a source, because its methods name them. Renkan calls none of those
// methods, so the types have no members. Code that uses one anyway fails by naming what is missing.

class FilterList internal constructor(private val filters: List<Any>) : List<Any> by filters

class MangasPage private constructor()

class Page private constructor()

interface SManga

interface SChapter

class SMangaUpdate private constructor()
