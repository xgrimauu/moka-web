package web;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

public final class CapturedStderr {

    @FunctionalInterface
    public interface Action {
        void run() throws Exception;
    }

    private CapturedStderr() {
    }

    public static synchronized String during(Action action) throws Exception {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    public static int occurrences(String printed, String text) {
        int count = 0;
        for (int index = printed.indexOf(text); index >= 0; index = printed.indexOf(text, index + text.length())) {
            count++;
        }
        return count;
    }
}
