package spatch.manager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Assembles the standalone headless Spatch APK from a lib-less template APK and the user's own
 * liborbit-jni-spotify.so (from an APKM or installed Spotify split), preserving 16 KB page alignment
 * for uncompressed native libraries on Android 15+. Pure Java so it runs in desktop tests too.
 */
final class OrbitAssembler {
    static final String MANIFEST_ENTRY = "assets/spatch/orbit-lib.txt";
    private static final int PAGE_ALIGN = 16384;
    private static final int WORD_ALIGN = 4;

    static final class Spec {
        final String spotifyVersion;
        final long spotifyCode;
        final String libPath;
        final String libSha256;

        Spec(String spotifyVersion, long spotifyCode, String libPath, String libSha256) {
            this.spotifyVersion = spotifyVersion;
            this.spotifyCode = spotifyCode;
            this.libPath = libPath;
            this.libSha256 = libSha256;
        }
    }

    private OrbitAssembler() {}

    static Spec readSpec(File templateApk) throws IOException {
        try (ZipFile zip = new ZipFile(templateApk)) {
            ZipEntry entry = zip.getEntry(MANIFEST_ENTRY);
            if (entry == null) throw new IOException("Template APK is missing " + MANIFEST_ENTRY);
            String text = new String(readAll(zip.getInputStream(entry)), StandardCharsets.UTF_8);
            String version = null;
            long code = 0;
            String libPath = null;
            String libSha = null;
            for (String raw : text.split("\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\\s+");
                if (parts.length >= 3 && "spotify".equals(parts[0])) {
                    version = parts[1];
                    code = Long.parseLong(parts[2]);
                } else if (parts.length >= 3 && "lib".equals(parts[0])) {
                    libPath = parts[1];
                    libSha = parts[2].toLowerCase(Locale.ROOT);
                }
            }
            if (version == null || libPath == null || libSha == null) {
                throw new IOException("Malformed " + MANIFEST_ENTRY);
            }
            return new Spec(version, code, libPath, libSha);
        }
    }

    static byte[] extractLibFromSplit(File splitApk, String libPath) throws IOException {
        try (ZipFile zip = new ZipFile(splitApk)) {
            ZipEntry entry = zip.getEntry(libPath);
            if (entry == null) return null;
            return readAll(zip.getInputStream(entry));
        }
    }

    static byte[] extractLibFromApkm(File apkm, String libPath) throws IOException {
        try (ZipFile outer = new ZipFile(apkm)) {
            ZipEntry preferred = outer.getEntry("split_config.arm64_v8a.apk");
            if (preferred != null) {
                byte[] found = extractFromNestedApk(outer.getInputStream(preferred), libPath);
                if (found != null) return found;
            }
            Enumeration<? extends ZipEntry> entries = outer.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (!e.isDirectory() && e.getName().endsWith(".apk")) {
                    byte[] found = extractFromNestedApk(outer.getInputStream(e), libPath);
                    if (found != null) return found;
                }
            }
            return null;
        }
    }

    private static byte[] extractFromNestedApk(InputStream nestedApkStream, String libPath) throws IOException {
        try (ZipInputStream zin = new ZipInputStream(nestedApkStream)) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null;) {
                if (libPath.equals(e.getName())) {
                    return readAll(zin);
                }
            }
        }
        return null;
    }

    static void assemble(File templateApk, byte[] libBytes, Spec spec, File unsignedOut) throws IOException {
        if (libBytes == null || libBytes.length == 0) {
            throw new IOException("Missing " + spec.libPath);
        }
        String actualSha = sha256(libBytes);
        if (!actualSha.equalsIgnoreCase(spec.libSha256)) {
            throw new IOException("Spotify library checksum mismatch (expected Spotify " + spec.spotifyVersion + ").");
        }
        File parent = unsignedOut.getParentFile();
        if (parent != null && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Could not create " + parent);
        }
        try (ZipFile template = new ZipFile(templateApk);
             CountingOutputStream counting = new CountingOutputStream(new FileOutputStream(unsignedOut));
             ZipOutputStream out = new ZipOutputStream(counting)) {
            Enumeration<? extends ZipEntry> entries = template.entries();
            while (entries.hasMoreElements()) {
                ZipEntry src = entries.nextElement();
                String name = src.getName();
                if (name.startsWith("META-INF/") || name.equals(spec.libPath)) continue;
                byte[] data = readAll(template.getInputStream(src));
                if (src.getMethod() == ZipEntry.STORED) {
                    int align = name.endsWith(".so") ? PAGE_ALIGN : WORD_ALIGN;
                    writeStoredAligned(out, counting, name, data, align);
                } else {
                    ZipEntry dst = new ZipEntry(name);
                    dst.setMethod(ZipEntry.DEFLATED);
                    out.putNextEntry(dst);
                    out.write(data);
                    out.closeEntry();
                }
            }
            writeStoredAligned(out, counting, spec.libPath, libBytes, PAGE_ALIGN);
            out.finish();
        }
    }

    private static void writeStoredAligned(ZipOutputStream out, CountingOutputStream counting,
            String name, byte[] data, int alignment) throws IOException {
        out.flush();
        long headerStart = counting.written;
        int nameLen = name.getBytes(StandardCharsets.UTF_8).length;
        // ZIP local file header is 30 fixed bytes + file name + extra field before entry data.
        int mod = (int) ((headerStart + 30 + nameLen) % alignment);
        int pad = mod == 0 ? 0 : (alignment - mod);

        CRC32 crc = new CRC32();
        crc.update(data);
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(data.length);
        entry.setCompressedSize(data.length);
        entry.setCrc(crc.getValue());
        if (pad > 0) entry.setExtra(new byte[pad]);

        out.putNextEntry(entry);
        out.write(data);
        out.closeEntry();
    }

    static String sha256(byte[] data) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        long written;

        CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override public void write(int b) throws IOException {
            out.write(b);
            written++;
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            written += len;
        }
    }
}
