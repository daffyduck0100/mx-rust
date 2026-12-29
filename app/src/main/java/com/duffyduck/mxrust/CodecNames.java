package com.duffyduck.mxrust;

/** Codec/container naming — logic in Rust core (logic.rs). */
final class CodecNames {
    private CodecNames() {}
    static String friendly(String mime, String codecs) { return RustCore.codecFriendlySafe(mime, codecs); }
    static String container(String nameOrPath) { return RustCore.containerNameSafe(nameOrPath); }
    static boolean isVideo(String mime) { return RustCore.mediaKindSafe(mime) == 1; }
    static boolean isAudio(String mime) { return RustCore.mediaKindSafe(mime) == 2; }
}
