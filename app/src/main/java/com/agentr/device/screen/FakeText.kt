package com.agentr.device.screen

import android.view.accessibility.AccessibilityNodeInfo

/**
 * Some apps (Telegram) give an empty field's placeholder as if it were its text, without marking it as a hint; once the
 * field has real text, they give that same placeholder as the hint. So it only shows after writing: what looked like the
 * text [before], in a field without a hint, is now the hint.
 */
internal fun wasPlaceholder(before: String, hintBefore: String?, hintAfter: String?): Boolean =
    before.isNotEmpty() && hintBefore.isNullOrEmpty() && hintAfter == before

/** [wasPlaceholder] for a field that has just been written to; reads it again. */
internal fun AccessibilityNodeInfo.hadPlaceholderAsText(before: String, hintBefore: String?): Boolean =
    before.isNotEmpty() && hintBefore.isNullOrEmpty() && refresh() && wasPlaceholder(before, hintBefore, hintText?.toString())
