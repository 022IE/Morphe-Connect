import app.morphe.extension.music.patches.jam.QueueCommand;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class EndpointForwardingTest {
    static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }
    static byte[] v(long n) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while ((n & ~127L) != 0) { out.write((int)(n & 127) | 128); n >>>= 7; }
        out.write((int)n); return out.toByteArray();
    }
    static byte[] field(int n, byte[] value) {
        return join(v(((long)n << 3) | 2), v(value.length), value);
    }
    static byte[] str(int n, String value) {
        return field(n, value.getBytes(StandardCharsets.US_ASCII));
    }
    static byte[] number(int n, int value) { return join(v((long)n << 3), v(value)); }
    static void same(byte[] a, byte[] b) {
        if (!Arrays.equals(a,b)) throw new AssertionError("Playback context changed");
    }
    static void reject(byte[] data) {
        try { QueueCommand.forwardWatch(data); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Invalid endpoint accepted");
    }
    public static void main(String[] args) {
        byte[] body = join(str(1,"abcdefghijk"),str(2,"PLtest123"),number(3,8),str(5,"CAQ"));
        byte[] watch = field(48687757,body);
        same(watch,QueueCommand.forwardWatch(watch));
        same(watch,QueueCommand.forwardWatch(join(str(2,"tracking"),watch)));
        byte[] playlist = field(52666186,join(str(1,"PLtest123"),number(2,7),
                str(4,"CAQ"),field(7,number(2,2))));
        same(playlist,QueueCommand.forwardWatch(playlist));
        byte[] alt = field(57703777,join(str(2,"PLtest123"),number(3,9)));
        same(alt,QueueCommand.forwardWatch(alt));
        byte[] positionOnly = field(48687757,join(str(2,"PLtest123"),number(3,4)));
        same(positionOnly,QueueCommand.forwardWatch(positionOnly));
        for (byte[] ok : new byte[][]{watch,playlist,alt,positionOnly}) {
            if (!QueueCommand.isLanPlayback(ok)) throw new AssertionError("Playback not recognized");
        }
        reject(join(watch,playlist));
        reject(join(watch,watch));
        reject(field(48687757,str(1,"bad")));
        reject(field(52666186,str(1,"")));
        reject(field(48687757,join(str(1,"abcdefghijk"),str(1,"abcdefghijk"))));
        reject(field(48687626,str(1,"browse")));
        reject(new byte[65537]);
        System.out.println("PASS: native watch, playlist, alternate, position, exact parameters, unrelated fields stripped, invalid targets rejected");
    }
}
