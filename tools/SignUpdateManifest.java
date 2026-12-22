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
        if (args == null || args.length == 0) {
            throw new IllegalArgumentException(
                "Usage: SignUpdateManifest --apk <apk> --code <versionCode> --name <versionName> "
                    + "--keystore <keystore> [--alias <alias>] [--package <pkg>] --out <manifest.json>");
        }

        Path apk = null;
        int versionCode = -1;
        String versionName = null;
        Path keystore = null;
        String alias = null;
        Path out = null;
        String packageName = "com.familytv.player";

        if (args[0].startsWith("--")) {
            for (int i = 0; i < args.length; i++) {
                String flag = args[i];
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing value for flag: " + flag);
                }
                String val = args[++i];
                switch (flag) {
                    case "--apk":
                        apk = Path.of(val);
                        break;
                    case "--code":
                        versionCode = Integer.parseInt(val);
                        break;
                    case "--name":
                        versionName = val;
                        break;
                    case "--keystore":
                        keystore = Path.of(val);
                        break;
                    case "--alias":
                        alias = val;
                        break;
                    case "--out":
                        out = Path.of(val);
                        break;
                    case "--package":
                        if (!val.isBlank()) packageName = val.trim();
                        break;
                    default:
                        throw new IllegalArgumentException("Unknown flag: " + flag);
                }
            }
        } else {
            if (args.length < 5 || args.length > 6) {
                throw new IllegalArgumentException(
                    "Expected 5 or 6 positional args: <apk> <code> <name> <keystore> <out> [package] "
                        + "(passwords must strictly be passed via TV_STORE_PASS / TV_KEY_PASS env vars)");
            }
            apk = Path.of(args[0]);
            versionCode = Integer.parseInt(args[1]);
            versionName = args[2];
            keystore = Path.of(args[3]);
            out = Path.of(args[4]);
            if (args.length > 5 && !args[5].isBlank()) {
                packageName = args[5].trim();
            }
        }

        if (apk == null || keystore == null || out == null || versionName == null) {
            throw new IllegalArgumentException("Missing required arguments");
        }
        if (versionCode < 1 || !versionName.matches("[0-9]+(?:\\.[0-9]+){1,3}(?:-[A-Za-z0-9.]+)?")) {
            throw new IllegalArgumentException("Invalid version: " + versionName + " (" + versionCode + ")");
        }

        if (alias == null || alias.isBlank()) {
            alias = System.getenv("TV_KEY_ALIAS");
        }
        if (alias == null || alias.isBlank()) {
            alias = "androiddebugkey";
        }

        boolean isDebugKey = "androiddebugkey".equals(alias)
            || keystore.getFileName().toString().equalsIgnoreCase("debug.keystore");

        String storePass = System.getenv("TV_STORE_PASS");
        if (storePass == null || storePass.isEmpty()) {
            if (isDebugKey) {
                storePass = "android";
            } else {
                throw new IllegalArgumentException("TV_STORE_PASS environment variable is required");
            }
        }
        String keyPass = System.getenv("TV_KEY_PASS");
        if (keyPass == null || keyPass.isEmpty()) {
            keyPass = storePass;
        }

        long size = Files.size(apk);
        String sha256 = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(apk)));
        long publishedAt = System.currentTimeMillis();

        KeyStore keys = KeyStore.getInstance(keystore.toFile(), storePass.toCharArray());
        PrivateKey key = (PrivateKey) keys.getKey(alias, keyPass.toCharArray());
        if (key == null) {
            throw new IllegalArgumentException("Key alias not found in keystore: " + alias);
        }

        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        String payload = packageName + "\n" + versionCode + "\n" + versionName
            + "\n" + size + "\n" + sha256 + "\n";
        signature.update(payload.getBytes(StandardCharsets.UTF_8));
        String encoded = Base64.getEncoder().encodeToString(signature.sign());

        String manifest = String.format(
            "{\"versionCode\":%d,\"versionName\":\"%s\",\"size\":%d,\"sha256\":\"%s\","
                + "\"publishedAt\":%d,\"signature\":\"%s\"}%n",
            versionCode, versionName, size, sha256, publishedAt, encoded);
        Files.writeString(out, manifest, StandardCharsets.UTF_8);
    }
}
