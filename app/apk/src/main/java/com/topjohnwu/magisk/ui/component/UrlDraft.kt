package com.topjohnwu.magisk.ui.component

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

// Keep saved text within the transfer handoff budget. Reject a long paste
// as one edit. Neither a valid prefix nor the previous URL may be submitted.
internal const val MAX_URL_LENGTH = 65_536

@Parcelize
internal data class UrlDraft(val text: String = "", val overflow: Boolean = false) : Parcelable {
    fun edit(value: String) = if (value.length > MAX_URL_LENGTH) {
        copy(overflow = true)
    } else {
        UrlDraft(value)
    }

    val acceptedText: String?
        get() = if (overflow || text.length > MAX_URL_LENGTH) null else text.trim()
}
