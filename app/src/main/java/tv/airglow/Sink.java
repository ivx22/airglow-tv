package tv.airglow;

/** Where a phone's picture and sound go. Called from network threads. */
interface Sink {
    void sessionStarted();
    /** A new picture format: always arrives before the first frame, and again when the phone rotates. */
    void videoFormat(byte[] sps, byte[] pps);
    /** One frame, as start-code separated units. */
    void videoFrame(byte[] data);
    void videoEnded();
    void audioStarted(AudioStream stream);
    void audioEnded();
    void volume(float linear);
    void nowPlaying(String title, String artist);
    void artwork(byte[] image);
    /** Play {@code cast.url} from {@code cast.start}. Replaces the phone's screen, or the previous video. */
    void castPlay(Cast cast);
    void castPlaying(boolean on);
    void castSeek(double seconds);
    Cast.State castState();
    /** Must have let go of the screen before this returns. */
    void castEnded();
    void sessionEnded();
}
