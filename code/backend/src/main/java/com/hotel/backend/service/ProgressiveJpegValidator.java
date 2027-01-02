package com.hotel.backend.service;

import javax.imageio.IIOException;
import java.util.Arrays;

/**
 * Validate an 8-bit progressive Huffman JPEG without reconstructing pixels (ITU-T T.81,
 * Annexes B, C and G). ImageIO's native progressive decoder stores 64 shorts per 8x8
 * block until the last scan. To consume refinement bits we only need to know which
 * coefficients are nonzero, so one long per block suffices. No image data is rewritten.
 *
 * One instance per upload. The caller checks the original dimensions and pixel limit
 * before any block arrays are allocated.
 */
final class ProgressiveJpegValidator {
    private final byte[] data;
    private final Component[] components = new Component[256];
    private final Huffman[] dc = new Huffman[4];
    private final Huffman[] ac = new Huffman[4];
    private final boolean[] quantization = new boolean[4];
    private int pos;
    private int mcuColumns;
    private int mcuRows;
    private int restartInterval;
    private int bitsLeft;
    private int bitBuffer;
    private int eobRun;

    private ProgressiveJpegValidator(byte[] data) {
        this.data = data;
    }

    static void validate(byte[] data, int width, int height) throws IIOException {
        new ProgressiveJpegValidator(data).readImage(width, height);
    }

    private void readImage(int width, int height) throws IIOException {
        require(marker() == 0xD8);
        while (true) {
            int tag = marker();
            if (tag == 0xD9) {
                require(mcuRows > 0);
                for (var component : components) {
                    if (component != null) {
                        require(component.precision[0] >= 0);
                    }
                }
                return;
            }
            int length = word();
            int end = pos + length - 2;
            require(length >= 2 && end <= data.length);
            switch (tag) {
                case 0xC2 -> frame(width, height);
                case 0xC4 -> readHuffmanTables(end);
                case 0xDB -> readQuantizationTables(end);
                case 0xDD -> restartInterval = word();
                case 0xDA -> {
                    scan(end);
                    continue;
                }
                default -> {
                    // APPn and COM are opaque, including any embedded thumbnail.
                    require((tag >= 0xE0 && tag <= 0xEF) || tag == 0xFE);
                    pos = end;
                }
            }
            require(pos == end);
        }
    }

    private void frame(int width, int height) throws IIOException {
        require(mcuRows == 0 && width > 0 && height > 0);
        require(next() == 8 && word() == height && word() == width);
        int count = next();
        require(count >= 1 && count <= 4);
        int maxH = 0, maxV = 0;
        for (int i = 0; i < count; i++) {
            int id = next(), sampling = next(), table = next();
            int h = sampling >> 4, v = sampling & 15;
            require(components[id] == null && h >= 1 && h <= 4 && v >= 1 && v <= 4 && table < 4);
            components[id] = new Component(h, v, table);
            maxH = Math.max(maxH, h);
            maxV = Math.max(maxV, v);
        }
        mcuColumns = ceilDiv(width, 8 * maxH);
        mcuRows = ceilDiv(height, 8 * maxV);
        for (var c : components) {
            if (c != null) {
                int columns = ceilDiv(width * c.h, 8 * maxH);
                int rows = ceilDiv(height * c.v, 8 * maxV);
                c.nonzero = new long[columns * rows];
            }
        }
    }

    private static int ceilDiv(int value, int unit) {
        return (value + unit - 1) / unit;
    }

    private void readQuantizationTables(int end) throws IIOException {
        while (pos < end) {
            int spec = next();
            require((spec >> 4) <= 1 && (spec & 15) < 4);
            for (int i = 0; i < 64; i++) {
                require(((spec >> 4) == 0 ? next() : word()) != 0);
            }
            quantization[spec & 15] = true;
        }
    }

    private void readHuffmanTables(int end) throws IIOException {
        while (pos < end) {
            int spec = next();
            require((spec >> 4) <= 1 && (spec & 15) < 4);
            Huffman[] tables = (spec >> 4) == 0 ? dc : ac;
            tables[spec & 15] = new Huffman(end);
        }
    }

    private void scan(int end) throws IIOException {
        int count = next();
        require(count >= 1 && count <= 4);
        var selected = new Component[count];
        int[] tables = new int[count];
        int blocksPerMcu = 0;
        for (int i = 0; i < count; i++) {
            var c = components[next()];
            require(c != null && quantization[c.table]);
            for (int j = 0; j < i; j++) {
                require(selected[j] != c);
            }
            selected[i] = c;
            tables[i] = next();
            require((tables[i] >> 4) < 4 && (tables[i] & 15) < 4);
            blocksPerMcu += c.h * c.v;
        }
        int start = next(), stop = next(), approximation = next();
        int high = approximation >> 4, low = approximation & 15;
        require(pos == end && low <= 13 && (high == 0 || high == low + 1));
        require(start == 0 ? stop == 0 : count == 1 && start <= stop && stop <= 63);
        for (var c : selected) {
            // Each successive scan must add precision. This also bounds how
            // often a compressed input can revisit the same coefficient band.
            require(start == 0 || c.precision[0] >= 0);
            for (int k = start; k <= stop; k++) {
                require(c.precision[k] == (high == 0 ? -1 : high));
                c.precision[k] = low;
            }
        }

        // A single-component scan has no padding at the right and bottom MCU edges.
        require(count == 1 || blocksPerMcu <= 10);
        int units = count == 1 ? selected[0].nonzero.length : mcuColumns * mcuRows;
        bitsLeft = 0;
        int restart = 0;
        for (int unit = 0; unit < units; unit++) {
            if (restartInterval > 0 && unit > 0 && unit % restartInterval == 0) {
                require(bitsLeft < 8 && eobRun == 0 && marker() == 0xD0 + (restart++ & 7));
                bitsLeft = 0;
            }
            if (start == 0) {
                for (int i = 0; i < count; i++) {
                    int blocks = count == 1 ? 1 : selected[i].h * selected[i].v;
                    dcBlocks(dc[tables[i] >> 4], blocks, high != 0);
                }
            } else {
                acBlock(ac[tables[0] & 15], selected[0].nonzero, unit, start, stop, high != 0);
            }
        }
        require(bitsLeft < 8 && eobRun == 0);
    }

    private void dcBlocks(Huffman table, int count, boolean refine) throws IIOException {
        if (refine) {
            bits(count);
            return;
        }
        require(table != null);
        for (int i = 0; i < count; i++) {
            int size = table.symbol();
            require(size <= 11);
            bits(size);
        }
    }

    private void acBlock(Huffman table, long[] masks, int block, int start, int stop, boolean refine)
            throws IIOException {
        require(table != null);
        long mask = masks[block];
        int k = start;
        while (k <= stop && eobRun == 0) {
            int symbol = table.symbol();
            int zeros = symbol >> 4, size = symbol & 15;
            if (size == 0 && zeros != 15) {
                eobRun = (1 << zeros) + bits(zeros);
                break;
            }
            require(size <= (refine ? 1 : 10));
            bits(size);
            // ZRL advances over 16 zero positions. Refinement also consumes a
            // correction bit for each preceding nonzero coefficient.
            if (refine) {
                while (k <= stop) {
                    if ((mask & (1L << k)) != 0) {
                        bits(1);
                    } else if (zeros-- == 0) {
                        break;
                    }
                    k++;
                }
            } else {
                k += zeros;
            }
            require(k <= stop);
            if (size != 0) {
                mask |= 1L << k;
            }
            k++;
        }
        if (eobRun > 0) {
            if (refine) {
                long remaining = (-1L << k) & (-1L >>> (63 - stop));
                bits(Long.bitCount(mask & remaining));
            }
            eobRun--;
        }
        masks[block] = mask;
    }

    // Keep a small bit reservoir. Never prefetch across a restart or the next scan.
    private boolean appendByte() {
        if (pos >= data.length) return false;
        int value = data[pos] & 255;
        if (value == 0xFF) {
            if (pos + 1 >= data.length || data[pos + 1] != 0) return false;
            pos++; // byte stuffing
        }
        pos++;
        bitBuffer = (bitBuffer << 8) | value;
        bitsLeft += 8;
        return true;
    }

    private int bits(int count) throws IIOException {
        // Values wider than 14 bits are correction bits and only skipped.
        while (bitsLeft < count) {
            require(appendByte());
        }
        bitsLeft -= count;
        return (bitBuffer >>> bitsLeft) & ((1 << count) - 1);
    }

    private int marker() throws IIOException {
        require(next() == 0xFF);
        int tag;
        do {
            tag = next();
        } while (tag == 0xFF);
        return tag;
    }

    private int word() throws IIOException {
        return (next() << 8) | next();
    }

    private int next() throws IIOException {
        require(pos >= 0 && pos < data.length);
        return data[pos++] & 255;
    }

    private static void require(boolean condition) throws IIOException {
        if (!condition) {
            throw new IIOException("Invalid progressive JPEG");
        }
    }

    private static final class Component {
        final int h, v, table;
        final int[] precision = new int[64];
        long[] nonzero;

        Component(int h, int v, int table) {
            this.h = h;
            this.v = v;
            this.table = table;
            Arrays.fill(precision, -1);
        }
    }

    // Canonical Huffman codes by length, with symbols held in the original input.
    private final class Huffman {
        final int[] fast = new int[256];
        final int[] limit = new int[17];
        final int[] offset = new int[17];

        Huffman(int end) throws IIOException {
            int code = 0;
            int symbols = pos + 16;
            int first = symbols;
            for (int length = 1; length <= 16; length++) {
                int count = next();
                offset[length] = symbols - code;
                symbols += count;
                limit[length] = code + count;
                require(limit[length] < (1 << length));
                code = limit[length] << 1;
            }
            require(symbols <= end && symbols - first <= 256);
            // Decode common prefixes with one lookup. Long codes and the last
            // partial byte before a marker use the full canonical table below.
            for (int length = 1; length <= 8; length++) {
                int shift = 8 - length;
                for (int prefix = limit[length - 1] << 1; prefix < limit[length]; prefix++) {
                    int symbol = data[offset[length] + prefix] & 255;
                    Arrays.fill(fast, prefix << shift, (prefix + 1) << shift, (length << 8) | symbol);
                }
            }
            pos = symbols;
        }

        int symbol() throws IIOException {
            int code = 0, first = 1;
            if (bitsLeft >= 8 || appendByte()) {
                int prefix = (bitBuffer >>> (bitsLeft - 8)) & 255;
                int entry = fast[prefix];
                if (entry != 0) {
                    bitsLeft -= entry >>> 8;
                    return entry & 255;
                }
                bitsLeft -= 8;
                code = prefix;
                first = 9;
            }
            for (int length = first; length <= 16; length++) {
                code = (code << 1) | bits(1);
                if (code < limit[length]) {
                    return data[offset[length] + code] & 255;
                }
            }
            throw new IIOException("Invalid JPEG Huffman code");
        }
    }
}
