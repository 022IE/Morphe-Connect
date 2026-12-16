package app.morphe.extension.music.shared;
public final class VideoInformation {
    public static boolean isVideoId(String text) {
        return text != null && text.matches("[A-Za-z0-9_-]{11}");
    }
}
