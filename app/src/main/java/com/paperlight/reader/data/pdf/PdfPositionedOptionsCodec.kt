package com.paperlight.reader.data.pdf

import org.json.JSONArray
import org.json.JSONObject

/** Stable encoding is part of job identity. Empty options retain the legacy representation. */
object PdfPositionedOptionsCodec {
    fun encode(options: PdfPositionedOptions): String {
        validate(options)
        if (options == PdfPositionedOptions()) return "{}"
        return JSONObject().put("version", if (options.ranges.any { it.override == PdfPositionedOverride.Rebuild }) 2 else 1)
            .put("ranges", JSONArray().also { a -> options.ranges.forEach { r ->
                a.put(JSONObject().put("start", r.startPage).put("end", r.endPage).put("override", r.override.name))
            } })
            .put("chapters", options.chapters?.let { chapters -> JSONArray().also { a -> chapters.forEach { c ->
                a.put(JSONObject().put("title", c.title).put("page", c.startPage))
            } } } ?: JSONObject.NULL).toString()
    }

    fun decode(json: String): PdfPositionedOptions {
        val root = JSONObject(json)
        if (root.length() == 0 || (root.has("coverRevision") && !root.has("version"))) return PdfPositionedOptions()
        require(root.getInt("version") in 1..2) { "Unsupported PDF conversion options." }
        val ranges = root.getJSONArray("ranges").let { a -> (0 until a.length()).map { i ->
            val r = a.getJSONObject(i)
            PdfPositionedRange(r.getInt("start"), r.getInt("end"), PdfPositionedOverride.valueOf(r.getString("override")))
        } }
        val chapters = if (root.isNull("chapters")) null else root.getJSONArray("chapters").let { a -> (0 until a.length()).map { i ->
            val c = a.getJSONObject(i)
            PdfPositionedChapter(c.getString("title"), c.getInt("page"))
        } }
        return PdfPositionedOptions(ranges, chapters).also(::validate)
    }

    private fun validate(options: PdfPositionedOptions) {
        require(options.ranges.size <= 10000 && (options.chapters?.size ?: 0) <= 10000) { "Too many PDF conversion options." }
        options.ranges.forEach { require(it.startPage in 1..10000 && it.endPage in it.startPage..10000) { "Invalid PDF page range." } }
        options.chapters?.forEach { require(it.startPage in 1..10000 && it.title.isNotBlank() && it.title.length <= 512) { "Invalid PDF chapter marker." } }
    }
}
