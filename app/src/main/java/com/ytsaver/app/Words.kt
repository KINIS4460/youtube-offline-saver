package com.ytsaver.app

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** 낱말이 중간에서 끊기지 않는 버튼 글. 화면 읽어주기(톡백)에는 원래 글을 넘긴다. */
fun Button.label(s: String) {
    text = Words.keep(s)
    contentDescription = s
}

/** 낱말이 중간에서 끊기지 않는 안내 글 */
fun MaterialAlertDialogBuilder.say(text: String): MaterialAlertDialogBuilder = setMessage(Words.keep(text))

/**
 * 안드로이드는 한글을 글자 단위로 줄바꿈해서 "있어/요"처럼 낱말이 끊긴다.
 * 낱말 안의 글자 사이에 "여기서 줄을 바꾸지 마"라는 보이지 않는 글자를 넣어서 띄어쓰기에서만 줄이 바뀌게 한다.
 */
object Words {
    private const val JOINER = '\u2060'

    fun keep(s: CharSequence): String {
        val sb = StringBuilder(s.length * 2)
        for (i in s.indices) {
            val c = s[i]
            if (c == JOINER) continue
            sb.append(c)
            val next = s.getOrNull(i + 1) ?: continue
            if (!c.isWhitespace() && !next.isWhitespace() && (hangul(c) || hangul(next))) sb.append(JOINER)
        }
        return sb.toString()
    }

    private fun hangul(c: Char) = c in '가'..'힣'

    /** 화면 안의 모든 설명 글에 한꺼번에 */
    fun keepAll(v: View) {
        when (v) {
            is ViewGroup -> for (i in 0 until v.childCount) keepAll(v.getChildAt(i))
            is EditText, is Button -> {}
            is TextView -> v.text = keep(v.text)
        }
    }
}
