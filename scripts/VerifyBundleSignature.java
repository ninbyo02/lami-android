import java.io.OutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.jar.JarFile;

/** Verify every AAB payload entry using the JDK's JAR signature verifier. */
class VerifyBundleSignature {
    private static boolean signatureMetadata(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("META-INF/")) {
            return false;
        }
        String file = upper.substring("META-INF/".length());
        return !file.contains("/") && (file.equals("MANIFEST.MF") || file.endsWith(".SF")
                || file.endsWith(".RSA") || file.endsWith(".DSA") || file.endsWith(".EC")
                || file.startsWith("SIG-"));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Expected signed AAB and certificate SHA-256");
        }
        try (JarFile jar = new JarFile(Path.of(args[0]).toFile(), true)) {
            var names = new HashSet<String>();
            var entries = jar.entries();
            boolean signedBaseManifest = false;
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (!names.add(entry.getName())) {
                    throw new SecurityException("Duplicate AAB entry");
                }
                if (entry.isDirectory() || signatureMetadata(entry.getName())) {
                    continue;
                }
                // JarFile validates signatures lazily, as the complete entry is read.
                try (var stream = jar.getInputStream(entry)) {
                    stream.transferTo(OutputStream.nullOutputStream());
                }
                var signers = entry.getCodeSigners();
                if (signers == null || signers.length != 1) {
                    throw new SecurityException("AAB entry must have exactly one signer");
                }
                var certificates = signers[0].getSignerCertPath().getCertificates();
                if (certificates.isEmpty()) {
                    throw new SecurityException("Missing AAB signer certificate");
                }
                // Java 17 compatibility: List.getFirst() was added in Java 21.
                var certificate = certificates.get(0);
                var fingerprint = HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
                if (!fingerprint.equals(args[1])) {
                    throw new SecurityException("Unexpected AAB upload certificate");
                }
                if (entry.getName().equals("base/manifest/AndroidManifest.xml")) {
                    signedBaseManifest = true;
                }
            }
            if (!signedBaseManifest) {
                throw new SecurityException("Missing signed AAB base manifest");
            }
        }
    }
}
