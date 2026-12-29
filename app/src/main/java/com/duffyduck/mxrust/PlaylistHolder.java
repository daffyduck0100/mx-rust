package com.duffyduck.mxrust;

import java.util.ArrayList;
import java.util.List;

/** In-memory playlist handoff from library to player (avoids huge intents). */
public final class PlaylistHolder {
    public static class Item {
        public String uri, title, path;
        public long size, mtime, durationMs;
        public boolean audio;
        public Item(String uri, String title, String path, long size, long mtime, long durationMs, boolean audio) {
            this.uri = uri; this.title = title; this.path = path;
            this.size = size; this.mtime = mtime; this.durationMs = durationMs; this.audio = audio;
        }
    }
    public static List<Item> items = new ArrayList<>();
    public static int index = 0;
    private PlaylistHolder() {}
}
