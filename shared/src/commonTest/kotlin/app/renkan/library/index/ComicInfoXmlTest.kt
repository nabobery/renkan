package app.renkan.library.index

import app.renkan.library.storage.PublicationDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ComicInfoXmlTest {

    private val date = PublicationDate(2003, 2, 5)

    private fun dateOf(xml: String): PublicationDate? = ComicInfoXml.publicationDate(xml.encodeToByteArray())

    private fun comicInfo(body: String) =
        """<?xml version="1.0" encoding="utf-8"?>
        <ComicInfo xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" note="a>b">$body</ComicInfo>"""

    @Test
    fun completeDateIsRead() {
        assertEquals(date, dateOf(comicInfo("<Title>Ch2 CBZ sample</Title><Year>2003</Year><Month>2</Month><Day>5</Day>")))
        assertEquals(date, dateOf(comicInfo("<Day> 05 </Day><Month>\n02\n</Month><Year>2003</Year>")))
        assertEquals(date, dateOf(comicInfo("<Year>&#50;0&#x30;3</Year><Month><![CDATA[2]]></Month><!-- c --><Day>5</Day><Empty/>")))
        assertEquals(date, ComicInfoXml.publicationDate(byteArrayOf(-17, -69, -65) + comicInfo("<Year>2003</Year><Month>2</Month><Day>5</Day>").encodeToByteArray()))
    }

    @Test
    fun incompleteOrInvalidDatesAreMissing() {
        val bodies = listOf(
            "<Year>2003</Year><Month>2</Month>",
            "<Year>2003</Year>",
            "<Year>2023</Year><Month>2</Month><Day>29</Day>",
            "<Year>-1</Year><Month>-1</Month><Day>-1</Day>",
            "<Year>2003</Year><Month>2</Month><Day></Day>",
            "<Year>２００３</Year><Month>2</Month><Day>5</Day>",
            "<Year>2003.0</Year><Month>2</Month><Day>5</Day>",
            "<Year>02003</Year><Month>2</Month><Day>5</Day>",
            "<Year>2003</Year><Year>2004</Year><Month>2</Month><Day>5</Day>",
            "<Year>2003</Year><Month>2</Month><Day>5<b/></Day>",
            "<Extra><Year>2003</Year><Month>2</Month><Day>5</Day></Extra>",
        )
        bodies.forEach { assertNull(dateOf(comicInfo(it)), it) }
    }

    @Test
    fun documentsWithDeclarationsOrUnknownReferencesAreIgnored() {
        val date = "<Year>2003</Year><Month>2</Month><Day>5</Day>"
        val documents = listOf(
            "<!DOCTYPE ComicInfo><ComicInfo>$date</ComicInfo>",
            "<!DOCTYPE ComicInfo SYSTEM \"file:///etc/passwd\"><ComicInfo>$date</ComicInfo>",
            "<!DOCTYPE c [<!ENTITY y \"2003\">]><ComicInfo><Year>&y;</Year><Month>2</Month><Day>5</Day></ComicInfo>",
            "<ComicInfo><Year>&y;</Year><Month>2</Month><Day>5</Day></ComicInfo>",
            "<ComicInfo><Year>2003</Year><Month>2</Month><Day>5</Day>",
            "<ComicInfo><Year>2003</Month></ComicInfo>",
            "<Other>$date</Other>",
            "<ComicInfo>$date</ComicInfo><ComicInfo/>",
            "text<ComicInfo>$date</ComicInfo>",
            "",
        )
        documents.forEach { assertNull(dateOf(it), it) }
        assertNull(ComicInfoXml.publicationDate(byteArrayOf(0x3C, -1, -2, 0x3E)))
    }

    @Test
    fun deepNestingIsRejected() {
        val deep = "<a>".repeat(1000) + "</a>".repeat(1000)
        assertNull(dateOf(comicInfo(deep + "<Year>2003</Year><Month>2</Month><Day>5</Day>")))
    }
}
