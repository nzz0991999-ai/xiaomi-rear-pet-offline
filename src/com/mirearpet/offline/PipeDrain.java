package com.mirearpet.offline;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.util.function.Consumer;

/** Drain both streams even after reaching the diagnostic capture limit. */
final class PipeDrain extends Thread {
    private final InputStream stream;
    private final Consumer<String> query;
    private final StringBuffer tail = new StringBuffer();

    PipeDrain(InputStream stream, Consumer<String> query) {
        super("RearPetPipe");
        this.stream = stream;
        this.query = query;
        setDaemon(true);
        start();
    }

    public void run() {
        if (stream == null) return;
        try (InputStreamReader reader = new InputStreamReader(stream)) {
            char[] chunk = new char[4096];
            StringBuilder line = new StringBuilder();
            int count;
            while ((count = reader.read(chunk)) != -1) {
                tail.append(chunk, 0, count);
                if (tail.length() > 65536) tail.delete(0, tail.length() - 65536);
                if (query == null) continue;
                for (int i = 0; i < count; i++) {
                    if (chunk[i] == '\n') {
                        if (line.indexOf("QUERY:") == 0) query.accept(line.substring(6));
                        line.setLength(0);
                    } else if (line.length() < 128) line.append(chunk[i]);
                }
            }
        } catch (IOException ignored) {}
    }

    String result() throws InterruptedException {
        join(350);
        return tail.toString().trim();
    }
}
