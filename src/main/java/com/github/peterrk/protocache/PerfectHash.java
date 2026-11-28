// Copyright (c) 2023, Ruan Kunliang.
// Use of this source code is governed by a BSD-style
// license that can be found in the LICENSE file.

package com.github.peterrk.protocache;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Random;

/**
 * A compact perfect-hash index used by ProtoCache maps.
 * Instances can either wrap encoded index data or be built from a key source.
 */
public class PerfectHash {
    final byte[] data;
    final int offset;
    final int byteSize;
    final int size;
    private final int section;

    /**
     * Creates a view over an encoded perfect-hash index.
     *
     * @param data encoded index data
     * @throws NullPointerException if {@code data} is {@code null}
     * @throws IllegalArgumentException if the data is too short
     */
    public PerfectHash(byte[] data) {
        this(data, 0);
    }

    PerfectHash(byte[] data, int offset) {
        if (data.length - offset < 4) {
            throw new IllegalArgumentException("too short data");
        }
        this.data = data;
        this.offset = offset;
        this.size = Data.getInt(data, offset) & 0xfffffff;
        if (size < 2) {
            section = 0;
            byteSize = 4;
            return;
        }
        section = calcSectionSize(size);
        int n = calcBitmapSize(section);
        if (size > 0xffff) {
            n += n / 2;
        } else if (size > 0xff) {
            n += n / 4;
        } else if (size > 24) {
            n += n / 8;
        }
        byteSize = n + 8;
        if (data.length - offset < byteSize) {
            throw new IllegalArgumentException("too short data");
        }
    }

    private PerfectHash(byte[] data, int size, int section) {
        this.data = data;
        this.offset = 0;
        this.size = size;
        this.section = section;
        this.byteSize = data.length;
    }

    private static int calcSectionSize(int size) {
        return Math.max(10, (int) ((size * 105L + 255) / 256));
    }

    private static int calcBitmapSize(int section) {
        return ((section * 3 + 31) & ~31) / 4;
    }

    private static int countValidSlot(long v) {
        // Each unused slot is encoded as a pair of set bits.
        return 32 - Long.bitCount(v & (v >>> 1) & 0x5555555555555555L);
    }

    private static void hashSlots(Hash.V128 h, int section, int[] out, int offset) {
        out[offset] = Integer.remainderUnsigned((int) h.low, section);
        out[offset + 1] = Integer.remainderUnsigned((int) (h.low >>> 32), section) + section;
        out[offset + 2] = Integer.remainderUnsigned((int) h.high, section) + section * 2;
    }

    private static int bit2(byte[] data, int offset, int pos) {
        int blk = pos >>> 2;
        int sft = (pos & 3) << 1;
        return (data[offset + blk] >>> sft) & 3;
    }

    private static void setBit2on11(byte[] data, int offset, int pos, int val) {
        int blk = pos >>> 2;
        int sft = (pos & 3) << 1;
        data[offset + blk] ^= (byte) ((~val & 3) << sft);
    }

    private static PerfectHash build(IKeySource src, int width, int[] order) {
        int size = src.total();
        int section = calcSectionSize(size);
        int bmsz = calcBitmapSize(section);
        int bytes = 8 + bmsz;
        if (bmsz > 8) {
            bytes += (bmsz / 8) * width;
        }
        byte[] data = new byte[bytes];

        Graph graph = new Graph(size);
        int[] free = new int[size];
        BitSet book = new BitSet(section*3);

        int tableOffset = 8 + bmsz;
        Data.putInt(data, 0, size);

        Random rand = new Random();
        for (int chance = 40; chance > 0; chance--) {
            int seed = rand.nextInt();
            Data.putInt(data, 4, seed);
            graph.init(seed, src);
            if (!graph.tear(free, book)) {
                continue;
            }
            graph.mapping(free, book, data, 8);
            if (bmsz > 8) {
                int cnt = 0;
                switch (width) {
                    case 4:
                        for (int i = 0; i < bmsz / 8; i++) {
                            Data.putInt(data, tableOffset + i * 4, cnt);
                            cnt += countValidSlot(Data.getLong(data, 8 + i * 8));
                        }
                        break;
                    case 2:
                        for (int i = 0; i < bmsz / 8; i++) {
                            Data.putShort(data, tableOffset + i * 2, (short) cnt);
                            cnt += countValidSlot(Data.getLong(data, 8 + i * 8));
                        }
                        break;
                    default:
                        for (int i = 0; i < bmsz / 8; i++) {
                            data[tableOffset + i] = (byte) cnt;
                            cnt += countValidSlot(Data.getLong(data, 8 + i * 8));
                        }
                        break;
                }
                if (cnt != size) {
                    throw new RuntimeException("item lost");
                }
            }
            PerfectHash index = new PerfectHash(data, size, section);
            if (order != null) {
                for (int i = 0; i < size; i++) {
                    int start = i * 3;
                    int slot = index.locate(graph.edges[start], graph.edges[start + 1], graph.edges[start + 2]);
                    order[slot] = i;
                }
            }
            return index;
        }

        throw new RuntimeException("fail to build perfect-hash");
    }

    /**
     * Builds a perfect-hash index for the keys supplied by {@code src}.
     * Keys must be stable and unique across each traversal.
     *
     * @param src repeatable key source
     * @return built perfect-hash index
     * @throws NullPointerException if {@code src} is {@code null}
     * @throws IllegalArgumentException if the reported key count is outside supported limits
     */
    public static PerfectHash build(IKeySource src) {
        return build(src, null);
    }

    // When requested, order maps each storage slot to its input position.
    static PerfectHash build(IKeySource src, int[] order) {
        int size = src.total();
        if (size < 0 || size > 0xfffffff) {
            throw new IllegalArgumentException("illegal size");
        }
        if (size > 0xffff) {
            return build(src, 4, order);
        } else if (size > 0xff) {
            return build(src, 2, order);
        } else if (size > 1) {
            return build(src, 1, order);
        } else {
            if (size == 1 && order != null) {
                order[0] = 0;
            }
            byte[] raw = new byte[4];
            Data.putInt(raw, 0, size);
            return new PerfectHash(raw, size, 0);
        }
    }

    /**
     * Returns a view of the encoded index bytes.
     *
     * @return encoded-data view
     */
    public Data.View getData() {
        return new Data.View(data, offset, offset + byteSize);
    }

    /**
     * Returns the number of indexed keys.
     *
     * @return key count
     */
    public int getSize() {
        return size;
    }

    int locate(byte[] key) {
        if (size < 2) {
            return 0;
        }
        return locate(Hash.hash128(key, seed()));
    }

    int locate(long key, int bytes) {
        if (size < 2) {
            return 0;
        }
        return locate(Hash.hashInteger(key, bytes, seed()));
    }

    private long seed() {
        return Integer.toUnsignedLong(Data.getInt(data, offset + 4));
    }

    private int locate(Hash.V128 hash) {
        int[] slots = new int[3];
        hashSlots(hash, section, slots, 0);
        return locate(slots[0], slots[1], slots[2]);
    }

    private int locate(int x, int y, int z) {
        int bitmapOffset = offset + 8;
        int m = bit2(data, bitmapOffset, x) + bit2(data, bitmapOffset, y) + bit2(data, bitmapOffset, z);
        int slot;
        switch (m % 3) {
            case 0:
                slot = x;
                break;
            case 1:
                slot = y;
                break;
            default:
                slot = z;
        }

        int a = slot >>> 5;
        int b = slot & 31;
        int tableOffset = bitmapOffset + calcBitmapSize(section);

        int off = 0;
        if (size > 0xffff) {
            off = Data.getInt(data, tableOffset + a * 4);
        } else if (size > 0xff) {
            off = (int) Data.getShort(data, tableOffset + a * 2) & 0xffff;
        } else if (size > 24) {
            off = (int) data[tableOffset + a] & 0xff;
        }

        long block = Data.getLong(data, bitmapOffset + a * 8);
        block |= 0xffffffffffffffffL << (b << 1);
        return off + countValidSlot(block);
    }

    /** Supplies a repeatable sequence of keys when building an index. */
    public interface IKeySource {
        /** Resets the source so the next read returns the first key. */
        void reset();
        /**
         * Returns the number of keys.
         *
         * @return key count
         */
        int total();
        /**
         * Returns the next key.
         *
         * @return key bytes
         */
        byte[] next();
    }

    private static final class Graph {
        final int[] edges;
        final int[] degree;
        // XOR of the remaining edge IDs incident on each slot.
        final int[] edgeXor;

        Graph(int size) {
            edges = new int[size * 3];
            int slots = calcSectionSize(size) * 3;
            degree = new int[slots];
            edgeXor = new int[slots];
        }

        private static boolean testAndSet(BitSet book, int pos) {
            if (book.get(pos)) {
                return false;
            }
            book.set(pos);
            return true;
        }

        public void init(int seed, IKeySource src) {
            Arrays.fill(degree, 0);
            Arrays.fill(edgeXor, 0);
            src.reset();
            int size = edges.length / 3;
            int section = degree.length / 3;
            for (int i = 0; i < size; i++) {
                int start = i * 3;
                Hash.V128 hash = Hash.hash128(src.next(), Integer.toUnsignedLong(seed));
                hashSlots(hash, section, edges, start);
                for (int j = start; j < start + 3; j++) {
                    int slot = edges[j];
                    degree[slot]++;
                    edgeXor[slot] ^= i;
                }
            }
        }

        public boolean tear(int[] free, BitSet book) {
            book.clear();
            int tail = 0;
            for (int i = free.length - 1; i >= 0; i--) {
                int start = i * 3;
                if (degree[edges[start]] == 1 || degree[edges[start + 1]] == 1 || degree[edges[start + 2]] == 1) {
                    book.set(i);
                    free[tail++] = i;
                }
            }

            for (int head = 0; head < tail; head++) {
                int edge = free[head];
                int start = edge * 3;
                for (int j = start; j < start + 3; j++) {
                    int slot = edges[j];
                    edgeXor[slot] ^= edge;
                    // At degree one the XOR identifies the only remaining edge.
                    if (--degree[slot] == 1 && testAndSet(book, edgeXor[slot])) {
                        free[tail++] = edgeXor[slot];
                    }
                }
            }
            return tail == free.length;
        }

        public void mapping(int[] free, BitSet book, byte[] data, int offset) {
            book.clear();
            Arrays.fill(data, offset, offset + calcBitmapSize(degree.length / 3), (byte) -1);

            for (int i = free.length - 1; i >= 0; i--) {
                int start = free[i] * 3;
                int a = edges[start];
                int b = edges[start + 1];
                int c = edges[start + 2];
                if (testAndSet(book, a)) {
                    book.set(b);
                    book.set(c);
                    int sum = bit2(data, offset, b) + bit2(data, offset, c);
                    setBit2on11(data, offset, a, (6 - sum) % 3);
                } else if (testAndSet(book, b)) {
                    book.set(c);
                    int sum = bit2(data, offset, a) + bit2(data, offset, c);
                    setBit2on11(data, offset, b, (7 - sum) % 3);
                } else if (testAndSet(book, c)) {
                    int sum = bit2(data, offset, a) + bit2(data, offset, b);
                    setBit2on11(data, offset, c, (8 - sum) % 3);
                } else {
                    throw new RuntimeException("broken graph");
                }
            }
        }
    }
}
