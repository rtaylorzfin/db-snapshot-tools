package io.github.rtaylorzfin.dbsnapshot;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Sorts a text file of lines in byte order (the lines are read as ISO-8859-1, so String order is byte order)
 * without holding it in memory: sorted runs of {@link #RUN_LINES} lines go to temporary files and are merged.
 */
final class ExternalSort {
    static final int RUN_LINES = 400_000;

    private ExternalSort() {
    }

    static void sort(Path in, Path out) throws IOException {
        sort(in, out, RUN_LINES);
    }

    static void sort(Path in, Path out, int runLines) throws IOException {
        List<Path> runs = new ArrayList<>();
        Path dir = out.toAbsolutePath().getParent();
        try (BufferedReader r = Files.newBufferedReader(in, StandardCharsets.ISO_8859_1)) {
            List<String> buf = new ArrayList<>();
            String line;
            while ((line = r.readLine()) != null) {
                buf.add(line);
                if (buf.size() >= runLines) {
                    runs.add(writeRun(buf, dir));
                    buf = new ArrayList<>();
                }
            }
            if (runs.isEmpty()) {   // fits in one run: sort straight into the output
                Collections.sort(buf);
                write(buf, out);
                return;
            }
            if (!buf.isEmpty()) {
                runs.add(writeRun(buf, dir));
            }
        }
        try {
            merge(runs, out);
        } finally {
            for (Path p : runs) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static Path writeRun(List<String> buf, Path dir) throws IOException {
        Collections.sort(buf);
        Path p = Files.createTempFile(dir, "run", ".tmp");
        write(buf, p);
        return p;
    }

    private static void write(List<String> lines, Path to) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(to, StandardCharsets.ISO_8859_1)) {
            for (String l : lines) {
                w.write(l);
                w.write('\n');
            }
        }
    }

    private static final class Head implements Comparable<Head> {
        final BufferedReader reader;
        String line;

        Head(BufferedReader reader, String line) {
            this.reader = reader;
            this.line = line;
        }

        @Override
        public int compareTo(Head o) {
            return line.compareTo(o.line);
        }
    }

    private static void merge(List<Path> runs, Path out) throws IOException {
        PriorityQueue<Head> pq = new PriorityQueue<>();
        List<BufferedReader> open = new ArrayList<>();
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.ISO_8859_1)) {
            for (Path p : runs) {
                BufferedReader r = Files.newBufferedReader(p, StandardCharsets.ISO_8859_1);
                open.add(r);
                String l = r.readLine();
                if (l != null) {
                    pq.add(new Head(r, l));
                }
            }
            while (!pq.isEmpty()) {
                Head h = pq.poll();
                w.write(h.line);
                w.write('\n');
                h.line = h.reader.readLine();
                if (h.line != null) {
                    pq.add(h);
                }
            }
        } finally {
            for (BufferedReader r : open) {
                r.close();
            }
        }
    }
}
