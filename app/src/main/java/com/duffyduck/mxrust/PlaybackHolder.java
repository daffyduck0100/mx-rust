package com.duffyduck.mxrust;

/**
 * Bridge between PlaybackService (notification / lock-screen / headset
 * controls) and the player owned by PlayerActivity. The Activity registers
 * itself while alive (it stays in the back stack when the user leaves to
 * the library or Home, so music keeps playing without a pause/resume
 * hiccup); the service only talks to this interface.
 */
public final class PlaybackHolder {
    public interface Controller {
        void togglePlayPause();
        void next();
        void previous();
        void seekTo(long positionMs);
        void stopPlayback();
        boolean isPlaying();
        long positionMs();
        long durationMs();
        float speed();
        String title();
        String uri();
    }

    public static volatile Controller controller;

    private PlaybackHolder() {}
}
