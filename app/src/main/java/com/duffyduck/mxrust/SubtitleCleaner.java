package com.duffyduck.mxrust;

/** ASS/SSA sanitizing — logic in Rust core (logic.rs). */
public final class SubtitleCleaner {
    private SubtitleCleaner() {}
    public static String clean(String text) { return RustCore.cleanSubtitleSafe(text); }
}
