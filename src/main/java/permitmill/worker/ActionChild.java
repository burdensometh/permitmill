package permitmill.worker;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Controlled subprocess. The only effect is a result on its private stdout pipe. */
public final class ActionChild {
    private ActionChild() {
    }

    static String digest(long attempt, String payload) {
        try {
            byte[] bytes = (attempt + "\n" + payload).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public static void main(String[] args) throws InterruptedException {
        if (args.length != 3) {
            throw new IllegalArgumentException("action expects an attempt, a delay and a payload");
        }
        long attempt = Long.parseLong(args[0]);
        long delay = Long.parseLong(args[1]);
        Attempt.checkPayload(args[2]);
        if (attempt < 1 || delay < 0 || delay > 5_000) {
            throw new IllegalArgumentException("invalid child arguments");
        }
        Thread.sleep(delay);
        System.out.println(digest(attempt, args[2]));
    }
}
