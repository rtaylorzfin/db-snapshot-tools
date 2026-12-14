package io.github.rtaylorzfin.dbsnapshot;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Classification of a table that declares a natural key, streamed over two sorted
 * {@code key_hash TAB real_hash} files (sorted by key hash, then real hash). Per key, after exact matches
 * (same real hash on both sides) are paired off, what is left on each side is the <i>pool</i>:
 * <ul>
 * <li>pools on neither side, or only surplus copies of rows both sides have: <b>duplicate copies</b>;</li>
 * <li>a pool on one side only: rows <b>lost</b> or <b>added</b>;</li>
 * <li>both pools non-empty and each made of one distinct row: <b>updated</b> (one pair per row; the surplus
 * copies are noted as lost/added or as duplicate copies). So before {X, X}, after {X, Z} is one update X to Z:
 * a copy of X was changed to Z, the other is unchanged;</li>
 * <li>otherwise (several different rows on a side): <b>ambiguous</b>: which became which is a guess, so the
 * group is counted and listed, never paired.</li>
 * </ul>
 * Rows with a NULL in a key column carry the key hash {@code null:<real_hash>}: they form no key group of
 * their own and are classified by content, as without a key; they are counted.
 * <p>
 * Nothing proportional to the table is held in memory: a key group is merged line by line, and what is kept
 * for it is bounded by {@link #POOL_CAP}. The rows to show go to spill files (when a spill directory is
 * given) and are joined with the rows files by {@link KeyedDetail}.
 */
final class KeyedCompare {
    /** Distinct pool rows kept per key group for the detail files; beyond it the group is still counted. */
    static final int POOL_CAP = 10_000;
    static final String NULL_PREFIX = "null:";

    long updated;
    long lost;
    long added;
    long dupRemoved;
    long dupAdded;
    long ambiguousGroups;
    long nullKeyBefore;
    long nullKeyAfter;
    /** Rows of groups too big to list (their counts are still exact). */
    long detailOmitted;

    final Path spillDir;
    private BufferedWriter lostOut;
    private BufferedWriter addedOut;
    private BufferedWriter pairsOut;
    private BufferedWriter ambBeforeOut;
    private BufferedWriter ambAfterOut;

    KeyedCompare(Path spillDir) {
        this.spillDir = spillDir;
    }

    /** One line of a key file: {@code key_hash TAB real_hash}. */
    private static final class Cursor {
        final BufferedReader reader;
        String kh;
        String rh;

        Cursor(BufferedReader reader) throws IOException {
            this.reader = reader;
            advance();
        }

        void advance() throws IOException {
            String l = reader.readLine();
            if (l == null) {
                kh = null;
                rh = null;
                return;
            }
            int tab = l.indexOf('\t');
            kh = tab < 0 ? l : l.substring(0, tab);
            rh = tab < 0 ? "" : l.substring(tab + 1);
        }
    }

    /** What is left of a key group on one side after exact matches, in aggregate (with a bounded list of rows). */
    private static final class Pool {
        long size;
        long truetoo;                  // rows whose hash is absent from the other side
        long distinct;
        String firstHash;
        boolean firstTrue;
        final List<String[]> entries = new ArrayList<>();   // {hash, count, "t"|"s"}
        boolean truncated;

        void add(String hash, long count, boolean isTrue) {
            size += count;
            if (isTrue) {
                truetoo += count;
            }
            if (distinct == 0) {
                firstHash = hash;
                firstTrue = isTrue;
            }
            distinct++;
            if (entries.size() < POOL_CAP) {
                entries.add(new String[]{hash, String.valueOf(count), isTrue ? "t" : "s"});
            } else {
                truncated = true;
            }
        }
    }

    static KeyedCompare run(Reader before, Reader after, Path spillDir) throws IOException {
        KeyedCompare k = new KeyedCompare(spillDir);
        try (BufferedReader bb = new BufferedReader(before); BufferedReader ba = new BufferedReader(after)) {
            k.merge(new Cursor(bb), new Cursor(ba));
        } finally {
            k.closeSpill();
        }
        return k;
    }

    private void merge(Cursor cb, Cursor ca) throws IOException {
        while (cb.kh != null || ca.kh != null) {
            int c = cb.kh == null ? 1 : ca.kh == null ? -1 : cb.kh.compareTo(ca.kh);
            String key = c <= 0 ? cb.kh : ca.kh;
            boolean nullKey = key.startsWith(NULL_PREFIX);
            Pool pb = new Pool();
            Pool pa = new Pool();
            // merge the two sides' rows of this key by real hash, one distinct hash at a time
            while ((cb.kh != null && cb.kh.equals(key)) || (ca.kh != null && ca.kh.equals(key))) {
                boolean hasB = cb.kh != null && cb.kh.equals(key);
                boolean hasA = ca.kh != null && ca.kh.equals(key);
                int d = !hasB ? 1 : !hasA ? -1 : cb.rh.compareTo(ca.rh);
                String hash = d <= 0 ? cb.rh : ca.rh;
                long nb = 0;
                long na = 0;
                if (d <= 0) {
                    while (cb.kh != null && cb.kh.equals(key) && cb.rh.equals(hash)) {
                        nb++;
                        cb.advance();
                    }
                }
                if (d >= 0) {
                    while (ca.kh != null && ca.kh.equals(key) && ca.rh.equals(hash)) {
                        na++;
                        ca.advance();
                    }
                }
                if (nullKey) {
                    nullKeyBefore += nb;
                    nullKeyAfter += na;
                }
                if (nb > na) {
                    pb.add(hash, nb - na, na == 0);
                } else if (na > nb) {
                    pa.add(hash, na - nb, nb == 0);
                }
            }
            decide(pb, pa);
        }
    }

    private void decide(Pool pb, Pool pa) throws IOException {
        if (pb.size == 0 && pa.size == 0) {
            return;
        }
        if (pb.truetoo == 0 && pa.truetoo == 0) {          // only extra copies of rows both sides have
            dupRemoved += pb.size;
            dupAdded += pa.size;
            return;
        }
        if (pa.size == 0) {
            lost += pb.truetoo;
            dupRemoved += pb.size - pb.truetoo;
            spillPool(pb, true, "lost");
        } else if (pb.size == 0) {
            added += pa.truetoo;
            dupAdded += pa.size - pa.truetoo;
            spillPool(pa, true, "added");
        } else if (pb.distinct == 1 && pa.distinct == 1) {
            long n = Math.min(pb.size, pa.size);
            updated += n;
            long extraB = pb.size - n;
            long extraA = pa.size - n;
            if (pb.firstTrue) {
                lost += extraB;
            } else {
                dupRemoved += extraB;
            }
            if (pa.firstTrue) {
                added += extraA;
            } else {
                dupAdded += extraA;
            }
            spillPair(pb.firstHash, pa.firstHash, n, pb.truncated || pa.truncated);
        } else {
            ambiguousGroups++;
            spillPool(pb, false, "ambB");
            spillPool(pa, false, "ambA");
        }
    }

    private BufferedWriter writer(String name) throws IOException {
        return Files.newBufferedWriter(spillDir.resolve(name), StandardCharsets.ISO_8859_1);
    }

    private void spillPool(Pool p, boolean onlyTrue, String which) throws IOException {
        if (spillDir == null) {
            return;
        }
        if (p.truncated) {
            detailOmitted += p.size;
            return;
        }
        for (String[] e : p.entries) {
            if (onlyTrue && !e[2].equals("t")) {
                continue;
            }
            BufferedWriter w;
            switch (which) {
                case "lost":
                    w = lostOut == null ? (lostOut = writer("lost.txt")) : lostOut;
                    break;
                case "added":
                    w = addedOut == null ? (addedOut = writer("added.txt")) : addedOut;
                    break;
                case "ambB":
                    w = ambBeforeOut == null ? (ambBeforeOut = writer("amb-before.txt")) : ambBeforeOut;
                    break;
                default:
                    w = ambAfterOut == null ? (ambAfterOut = writer("amb-after.txt")) : ambAfterOut;
            }
            long n = Long.parseLong(e[1]);
            for (long i = 0; i < n; i++) {
                w.write(e[0]);
                w.write('\n');
            }
        }
    }

    private void spillPair(String hb, String ha, long n, boolean truncated) throws IOException {
        if (spillDir == null) {
            return;
        }
        if (truncated) {
            detailOmitted += n;
            return;
        }
        if (pairsOut == null) {
            pairsOut = writer("pairs.txt");
        }
        for (long i = 0; i < n; i++) {
            pairsOut.write(hb + "\t" + ha + "\n");
        }
    }

    private void closeSpill() throws IOException {
        for (BufferedWriter w : new BufferedWriter[]{lostOut, addedOut, pairsOut, ambBeforeOut, ambAfterOut}) {
            if (w != null) {
                w.close();
            }
        }
    }

    boolean has(String spillFile) {
        return spillDir != null && Files.isRegularFile(spillDir.resolve(spillFile));
    }

    /** Removes the spill directory. */
    void cleanup() throws IOException {
        if (spillDir == null || !Files.isDirectory(spillDir)) {
            return;
        }
        try (java.util.stream.Stream<Path> s = Files.list(spillDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Files.deleteIfExists(p);
            }
        }
        Files.deleteIfExists(spillDir);
    }
}
