package io.github.rtaylorzfin.dbsnapshot;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Passes the sorted {@code key_hash TAB real_hash} lines of a key file through and counts, without holding
 * anything but the previous key hash: rows with a NULL in a key column, and rows that share a key with
 * another row (a key should be unique).
 */
final class KeyStatsStream extends OutputStream {
    private final OutputStream out;
    private final StringBuilder current = new StringBuilder();
    private String previous;
    private boolean inKey = true;
    private boolean previousCounted;
    long rows;
    long nullKeyRows;
    long duplicateKeys;
    long duplicateRows;

    KeyStatsStream(OutputStream out) {
        this.out = out;
    }

    @Override
    public void write(int b) throws IOException {
        out.write(b);
        scan((byte) b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        out.write(b, off, len);
        for (int i = off; i < off + len; i++) {
            scan(b[i]);
        }
    }

    private void scan(byte b) {
        if (b == '\n') {
            endOfLine();
        } else if (inKey) {
            if (b == '\t') {
                inKey = false;
            } else {
                current.append((char) (b & 0xff));
            }
        }
    }

    private void endOfLine() {
        String kh = current.toString();
        rows++;
        if (kh.startsWith(KeyedCompare.NULL_PREFIX)) {
            nullKeyRows++;
        } else if (kh.equals(previous)) {
            duplicateRows++;
            if (!previousCounted) {
                duplicateKeys++;
                previousCounted = true;
            }
        } else {
            previousCounted = false;
        }
        previous = kh;
        current.setLength(0);
        inKey = true;
    }

    @Override
    public void flush() throws IOException {
        out.flush();
    }
}
