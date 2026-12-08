package com.autograder.shared;

import java.nio.charset.StandardCharsets;

/** Text rule shared by everything persisted as JSONB: PostgreSQL rejects NUL and unpaired surrogates. */
public final class StoredText {

    private StoredText() {
    }

    public static boolean isStorable(String text) {
        // canEncode is false for unpaired UTF-16 surrogates.
        return text.indexOf('\u0000') < 0 && StandardCharsets.UTF_8.newEncoder().canEncode(text);
    }
}
