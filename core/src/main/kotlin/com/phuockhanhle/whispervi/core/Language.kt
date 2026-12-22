package com.phuockhanhle.whispervi.core

enum class Language(val code: String, val label: String) {
    ENGLISH("en", "English"),
    FRENCH("fr", "French");

    companion object {
        fun fromCode(code: String?): Language? = entries.firstOrNull { it.code == code }
    }
}

const val SAMPLE_RATE = 16_000
