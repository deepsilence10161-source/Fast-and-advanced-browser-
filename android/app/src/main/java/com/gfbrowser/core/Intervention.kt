package com.gfbrowser.core

/** Checkpoint / login-wall / 2FA / CAPTCHA detection over page text + URL + title. */
object Intervention {
    val markers: List<String> = listOf(
        "captcha",
        "verify you are human",
        "unusual activity",
        "security checkpoint",
        "two-factor authentication",
        "enter the code",
        "login_required",
        "confirm it's you",
        "suspicious login",
        "we detected unusual",
    )

    fun detect(url: String, title: String, bodyText: String): Verdict {
        val haystack = (url + "\n" + title + "\n" + bodyText).lowercase()
        val found = markers.filter { haystack.contains(it) }
        return Verdict(required = found.isNotEmpty(), markers = found)
    }
}

data class Verdict(val required: Boolean, val markers: List<String>)
