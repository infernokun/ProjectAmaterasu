package com.infernokun.amaterasu.utils;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Writes a plain POSIX tar of regular files: ustar headers, with a PAX header for paths that do not fit. Enough for
 * the Docker agent's image builds; no links, devices or directories.
 */
public final class TarWriter {
    static final int BLOCK = 512;

    private final OutputStream out;
    private long written;

    public TarWriter(OutputStream out) {
        this.out = out;
    }

    /** Body of one file; it must write exactly the size given. */
    @FunctionalInterface
    public interface Body {
        void writeTo(OutputStream out) throws IOException;
    }

    public void file(String name, int mode, byte[] content) throws IOException {
        file(name, mode, content.length, sink -> sink.write(content));
    }

    public void file(String name, int mode, long size, Body body) throws IOException {
        byte[] path = name.getBytes(StandardCharsets.UTF_8);
        if (path.length > 100) {
            byte[] pax = paxRecord("path", name);
            writeHeader(paxName(name), 0644, pax.length, (byte) 'x');
            write(pax);
            pad();
        }
        writeHeader(path.length > 100 ? truncated(name) : name, mode, size, (byte) '0');
        long before = written;
        body.writeTo(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                TarWriter.this.write(new byte[]{(byte) b});
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
                written += len;
            }
        });
        if (written - before != size) {
            throw new IOException(name + " was " + (written - before) + " bytes, not the " + size + " announced");
        }
        pad();
    }

    /** The two empty blocks that end an archive. */
    public void finish() throws IOException {
        write(new byte[BLOCK * 2]);
        out.flush();
    }

    private void writeHeader(String name, int mode, long size, byte type) throws IOException {
        byte[] header = new byte[BLOCK];
        put(header, 0, 100, name.getBytes(StandardCharsets.UTF_8));
        octal(header, 100, 8, mode);
        octal(header, 108, 8, 0);
        octal(header, 116, 8, 0);
        octal(header, 124, 12, size);
        octal(header, 136, 12, 0);
        header[156] = type;
        put(header, 257, 6, "ustar\0".getBytes(StandardCharsets.US_ASCII));
        put(header, 263, 2, "00".getBytes(StandardCharsets.US_ASCII));
        put(header, 265, 32, "root".getBytes(StandardCharsets.US_ASCII));
        put(header, 297, 32, "root".getBytes(StandardCharsets.US_ASCII));
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        long sum = 0;
        for (byte b : header) {
            sum += b & 0xff;
        }
        octal(header, 148, 7, sum);
        write(header);
    }

    static byte[] paxRecord(String key, String value) {
        String body = " " + key + "=" + value + "\n";
        int bodyLength = body.getBytes(StandardCharsets.UTF_8).length;
        // The length counts its own digits
        int length = bodyLength + String.valueOf(bodyLength).length();
        if (String.valueOf(length).length() != String.valueOf(bodyLength).length()) {
            length = bodyLength + String.valueOf(length).length();
        }
        return (length + body).getBytes(StandardCharsets.UTF_8);
    }

    private static String paxName(String name) {
        String base = name.substring(name.lastIndexOf('/') + 1);
        return truncated("PaxHeaders/" + base);
    }

    private static String truncated(String name) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 100) {
            return name;
        }
        // Cut on a character boundary; the PAX path is the real one
        String cut = name;
        while (cut.getBytes(StandardCharsets.UTF_8).length > 100) {
            cut = cut.substring(0, cut.length() - 1);
        }
        return cut;
    }

    private static void put(byte[] header, int offset, int length, byte[] value) {
        System.arraycopy(value, 0, header, offset, Math.min(length, value.length));
    }

    private static void octal(byte[] header, int offset, int length, long value) {
        String digits = Long.toOctalString(value);
        String padded = "0".repeat(Math.max(0, length - 1 - digits.length())) + digits;
        put(header, offset, length - 1, padded.getBytes(StandardCharsets.US_ASCII));
        header[offset + length - 1] = 0;
    }

    private void pad() throws IOException {
        int rest = (int) (written % BLOCK);
        if (rest != 0) {
            write(new byte[BLOCK - rest]);
        }
    }

    private void write(byte[] bytes) throws IOException {
        out.write(bytes);
        written += bytes.length;
    }
}
