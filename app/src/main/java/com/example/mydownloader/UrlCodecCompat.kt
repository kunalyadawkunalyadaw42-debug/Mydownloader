package com.example.mydownloader

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset

/**
 * Compatibility bridge for API 26–32 where java.net.URLDecoder.decode(String, Charset)
 * and java.net.URLEncoder.encode(String, Charset) (added in API 33) are unavailable.
 */
object UrlCodecCompat {
    @JvmStatic
    fun decode(s: String, charset: Charset): String =
        URLDecoder.decode(s, charset.name())

    @JvmStatic
    fun encode(s: String, charset: Charset): String =
        URLEncoder.encode(s, charset.name())
}
