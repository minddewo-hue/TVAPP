import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.HexFormat;

final class SignUpdateManifest {
    public static void main(String[] args) throws Exception {
        Path apk = Path.of(args[0]);
        int versionCode = Integer.parseInt(args[1]);
        String versionName = args[2];
        Path keystore = Path.of(args[3]);
        if (versionCode < 1 || !versionName.matches("[0-9]+(?:\\.[0-9]+){1,3}(?:-[A-Za-z0-9.]+)?")) {
            throw new IllegalArgumentException("Invalid version");
        }
        long size = Files.size(apk);
        String sha256 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(apk)));
        // Two call conventions:
        //   <apk> <code> <ver> <keystore> <alias> <password> <out> [package]
        //   <apk> <code> <ver> <keystore> <out> [package]   (debug keystore, password "android")
        // Disambiguate by the keystore argument: a key alias names a key, not a file.
        char[] password;
        String alias;
        Path out;
        String packageName;
        if (args.length >= 8) {
            // <apk> <code> <ver> <keystore> <alias> <password> <out> [package]
            password = args[5].toCharArray();
            alias = args[4];
            out = Path.of(args[6]);
            packageName = args.length > 7 ? args[7] : "com.familytv.player";
        } else {
            // <apk> <code> <ver> <keystore> <out> [package]   (debug keystore, password "android")
            password = "android".toCharArray();
            alias = "androiddebugkey";
            out = Path.of(args[4]);
            packageName = args.length > 5 && !Files.isRegularFile(Path.of(args[5]))
                    ? args[5] : "com.familytv.player";
        }
        if (packageName == null || packageName.isBlank()) {
            packageName = "com.familytv.player";
        }
        KeyStore keys = KeyStore.getInstance(keystore.toFile(), password);
        PrivateKey key = (PrivateKey) keys.getKey(alias, password);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        String payload = packageName + "\n" + versionCode + "\n" + versionName
                + "\n" + size + "\n" + sha256 + "\n";
        signature.update(payload.getBytes(StandardCharsets.UTF_8));
        String encoded = Base64.getEncoder().encodeToString(signature.sign());
        String manifest = String.format(
                "{\"versionCode\":%d,\"versionName\":\"%s\",\"size\":%d,\"sha256\":\"%s\",\"signature\":\"%s\"}%n",
                versionCode, versionName, size, sha256, encoded);
        Files.writeString(out, manifest, StandardCharsets.UTF_8);
    }
}
