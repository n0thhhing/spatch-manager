package spatch.manager;

import java.io.File;
import java.nio.file.Files;

/** Desktop verification for OrbitAssembler + Keys.sign on a real template APK and Spotify arm64 split. */
public final class OrbitAssembleTest {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: OrbitAssembleTest <template.apk> <split_config.arm64_v8a.apk> <out-signed.apk>");
            System.exit(2);
        }
        File template = new File(args[0]);
        File split = new File(args[1]);
        File signedOut = new File(args[2]);

        OrbitAssembler.Spec spec = OrbitAssembler.readSpec(template);
        if (!"9.2.0.2053".equals(spec.spotifyVersion) || !"lib/arm64-v8a/liborbit-jni-spotify.so".equals(spec.libPath)) {
            throw new AssertionError("Unexpected spec: " + spec.spotifyVersion + " " + spec.libPath);
        }
        byte[] libBytes = OrbitAssembler.extractLibFromSplit(split, spec.libPath);
        if (libBytes == null || libBytes.length < 1_000_000) {
            throw new AssertionError("Failed to extract Orbit native library from split");
        }
        File tmpDir = Files.createTempDirectory("orbit-assemble-test").toFile();
        try {
            File unsigned = new File(tmpDir, "unsigned-orbit.apk");
            OrbitAssembler.assemble(template, libBytes, spec, unsigned);
            Keys keys = Keys.loadOrCreate(tmpDir);
            keys.sign(unsigned, signedOut);
            System.out.println("OrbitAssembleTest: assembled and signed " + signedOut + " (" + signedOut.length() + " bytes)");
        } finally {
            deleteRec(tmpDir);
        }
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }
}
