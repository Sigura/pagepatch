package com.pagepatch.core

class PdfError(val code: Code, message: String, val details: Any? = null) : RuntimeException(message) {
    enum class Code { INVALID_RANGE, INVALID_PDF, ENCRYPTED, BAD_PASSWORD, UNSUPPORTED_ENCRYPTION, NOT_FOUND, UNSUPPORTED, NO_GLYPH_SOURCE, INVALID_EDIT }
}
