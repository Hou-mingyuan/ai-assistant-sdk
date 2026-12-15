package com.aiassistant.util;

/** Prefix bounded in UTF-16 units, without splitting a supplementary code point. */
public final class Utf16 {
    private Utf16() {}

    public static String prefix(String text, int maxUnits) {
        if (maxUnits < 0) throw new IllegalArgumentException("Negative text bound");
        if (text.length() <= maxUnits) return text;
        int end = maxUnits;
        if (end > 0 && Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))) end--;
        return text.substring(0, end);
    }
}
