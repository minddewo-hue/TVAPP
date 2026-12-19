package com.familytv.player;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@SuppressWarnings("deprecation")
final class AppUpdater {
    private static final String TAG = "FamilyTvUpdate";
    private static final String FALLBACK_ORIGIN = BuildConfig.UPDATE_ORIGIN;
    private static final long MAX_APK = 50L * 1024 * 1024;
    private static final long AUTO_CHECK_INTERVAL_MS = 30L * 60 * 1000;
    private static final Executor WORKER = Executors.newSingleThreadExecutor();

    private final PlayerActivity activity;
    private final android.os.Handler scheduler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable autoCheckTask = new Runnable() {
        @Override public void run() {
            if (closed) return;
            check(false);
            scheduler.postDelayed(this, AUTO_CHECK_INTERVAL_MS);
        }
    };
    private boolean busy;
    private boolean waitingForPermission;
    private boolean installReady;
    private int promptedVersionCode;
    private boolean closed;
    private AlertDialog prompt;

    AppUpdater(PlayerActivity activity) {
        this.activity = activity;
    }

    private String updateOrigin() {
        String base = activity.serverBaseUrl();
        if (base != null && !base.trim().isEmpty()) {
            return base.trim().replaceAll("/+$", "");
        }
        return FALLBACK_ORIGIN == null ? "" : FALLBACK_ORIGIN.trim().replaceAll("/+$", "");
    }

    private String updateChannel() {
        return activity.getPackageName().endsWith(".test") ? "family-tv-phone" : "family-tv";
    }

    private String updateRoot() {
        return "/updates/" + updateChannel() + "/";
    }

    void check(boolean manual) {
        String origin = updateOrigin();
        if (origin.isEmpty() || closed || busy || waitingForPermission || installReady || (prompt != null && prompt.isShowing())) {
            return;
        }
        busy = true;
        WORKER.execute(() -> {
            Release release = null;
            String failDetail = null;
            try {
                release = readRelease(origin);
            } catch (InvalidUpdate error) {
                failDetail = error.getMessage();
                Log.w(TAG, "Update check invalid: " + failDetail);
            } catch (Exception error) {
                failDetail = error.getMessage();
                Log.w(TAG, "Update check failed", error);
            }
            Release result = release;
            String errorDetail = failDetail;
            activity.runOnUiThread(() -> {
                busy = false;
                if (closed) return;
                if (result == null) {
                    if (manual) {
                        if (errorDetail != null && !errorDetail.trim().isEmpty()) {
                            Toast.makeText(activity,
                                activity.getString(R.string.update_check_failed) + " (" + errorDetail + ")",
                                Toast.LENGTH_LONG).show();
                        } else if (errorDetail != null) {
                            toast(R.string.update_check_failed);
                        } else {
                            toast(R.string.update_current);
                        }
                    }
                } else if (manual || result.versionCode > promptedVersionCode) {
                    if (activity.hasWindowFocus()) offer(result);
                    else pendingRelease = result;
                }
            });
        });
    }

    private Release pendingRelease;

    void windowFocused() {
        if (!closed && pendingRelease != null) {
            Release release = pendingRelease;
            pendingRelease = null;
            activity.getWindow().getDecorView().post(() -> {
                if (!closed && activity.hasWindowFocus()) offer(release);
                else if (!closed) pendingRelease = release;
            });
        }
    }

    void resume() {
        scheduler.removeCallbacks(autoCheckTask);
        scheduler.postDelayed(autoCheckTask, AUTO_CHECK_INTERVAL_MS);
        if (waitingForPermission) {
            waitingForPermission = false;
            if (activity.getPackageManager().canRequestPackageInstalls()) launchInstaller();
            else {
                installReady = false;
                toast(R.string.update_permission);
            }
        }
    }

    void close() {
        closed = true;
        scheduler.removeCallbacks(autoCheckTask);
        if (prompt != null) prompt.dismiss();
    }

    private void offer(Release release) {
        if (prompt != null && prompt.isShowing()) return;
        promptedVersionCode = release.versionCode;
        prompt = new AlertDialog.Builder(activity).setTitle(R.string.update_available)
                .setMessage(activity.getString(R.string.update_summary, release.versionName))
                .setNegativeButton(R.string.update_later, null)
                .setPositiveButton(R.string.update_install, (dialog, which) -> {
                    dialog.dismiss();
                    download(release);
                })
                .show();
    }

    private void download(Release release) {
        busy = true;
        toast(R.string.update_downloading);
        WORKER.execute(() -> {
            int failure = 0;
            try {
                try {
                    stage(release);
                } catch (java.net.SocketTimeoutException | java.net.SocketException error) {
                    stage(release);
                }
            } catch (InvalidUpdate error) {
                failure = R.string.update_verification_failed;
                Log.w(TAG, error.getMessage());
            } catch (Exception error) {
                failure = R.string.update_download_failed;
                Log.w(TAG, "Could not stage update", error);
            }
            int message = failure;
            activity.runOnUiThread(() -> {
                busy = false;
                if (closed) return;
                if (message != 0) {
                    showError(message);
                    return;
                }
                installReady = true;
                Log.i(TAG, "Verified update " + release.versionCode);
                launchInstaller();
            });
        });
    }

    private void launchInstaller() {
        if (!installReady) return;
        if (activity.updatesLocked()) {
            installReady = false;
            toast(R.string.update_locked);
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
                waitingForPermission = true;
                try {
                    activity.unlockForSystemFlow();
                    activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.getPackageName())));
                    return;
                } catch (android.content.ActivityNotFoundException unavailable) {
                    waitingForPermission = false;
                }
            }
            installReady = false;
            Uri updateUri = UpdateFileProvider.uri(activity);
            Intent install = new Intent(Intent.ACTION_INSTALL_PACKAGE);
            install.setDataAndType(updateUri, UpdateFileProvider.MIME);
            install.setClipData(ClipData.newRawUri("Family TV update", updateUri));
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                activity.unlockForSystemFlow();
                activity.startActivity(install);
            } catch (android.content.ActivityNotFoundException unavailable) {
                install.setAction(Intent.ACTION_VIEW);
                activity.unlockForSystemFlow();
                activity.startActivity(install);
            }
        } catch (RuntimeException error) {
            waitingForPermission = false;
            installReady = false;
            Log.w(TAG, "Could not open system installer", error);
            showError(R.string.update_installer_failed);
        }
    }

    private Release readRelease(String origin) throws Exception {
        HttpURLConnection connection = connect(origin, updateRoot() + "version.json");
        try (InputStream input = connection.getInputStream()) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[2048];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (body.size() + count > 8192) throw new IOException("Manifest too large");
                body.write(buffer, 0, count);
            }
            JSONObject json = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
            Release release = new Release(json.getInt("versionCode"), json.getString("versionName"),
                    json.getLong("size"), json.getString("sha256"));
            if (release.versionCode <= 0 || !release.versionName.matches("[0-9]+(?:\\.[0-9]+){1,3}(?:-[A-Za-z0-9.]+)?")
                    || release.size <= 0 || release.size > MAX_APK
                    || !release.sha256.matches("[0-9a-f]{64}")) throw new IOException("Invalid release");
            PackageInfo installed = installed();
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(CertificateFactory.getInstance("X.509").generateCertificate(
                    new ByteArrayInputStream(signer(installed))).getPublicKey());
            signature.update(release.payload(activity.getPackageName()).getBytes(StandardCharsets.UTF_8));
            if (!signature.verify(Base64.decode(json.getString("signature"), Base64.NO_WRAP))) {
                throw new InvalidUpdate("签名证书不一致，请先卸载旧版再安装新版");
            }
            return release.versionCode > installed.versionCode ? release : null;
        } finally {
            connection.disconnect();
        }
    }

    private void stage(Release release) throws Exception {
        File destination = UpdateFileProvider.apk(activity.getCacheDir());
        File directory = destination.getParentFile();
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Update directory unavailable");
        File partial = new File(directory, "download.part.apk");
        HttpURLConnection connection = connect(updateOrigin(), updateRoot() + updateChannel() + "-" + release.versionCode + ".apk");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(partial)) {
                byte[] buffer = new byte[16384];
                for (int count; (count = input.read(buffer)) != -1;) {
                    total += count;
                    if (total > release.size) throw new InvalidUpdate("APK larger than signed size");
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                }
            }
            if (total != release.size || !MessageDigest.isEqual(digest.digest(), decodeHex(release.sha256))) {
                throw new InvalidUpdate("APK hash or size differs from signed manifest");
            }
            // The installed signer authenticated the full APK digest. Android verifies the APK
            // again at install time, including package identity and upgrade signature.
            if (!partial.renameTo(destination)) throw new IOException("Could not stage update");
        } finally {
            connection.disconnect();
            partial.delete();
        }
    }

    private static byte[] decodeHex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        return bytes;
    }

    private PackageInfo installed() throws PackageManager.NameNotFoundException {
        return activity.getPackageManager().getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNATURES);
    }

    private static byte[] signer(PackageInfo info) throws IOException {
        if (info.signatures == null || info.signatures.length != 1) throw new IOException("Expected one signer");
        return info.signatures[0].toByteArray();
    }

    private static HttpURLConnection connect(String origin, String path) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + path).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(6000);
        connection.setReadTimeout(10000);
        int status;
        try {
            connection.setRequestProperty("Accept-Encoding", "identity");
            status = connection.getResponseCode();
        } catch (IOException error) {
            connection.disconnect();
            throw error;
        }
        if (status != 200) {
            connection.disconnect();
            throw new IOException("Update endpoint returned HTTP " + status);
        }
        return connection;
    }

    private void toast(int text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }

    private void showError(int text) {
        prompt = new AlertDialog.Builder(activity).setMessage(text)
                .setPositiveButton(android.R.string.ok, null).show();
    }

    private static final class InvalidUpdate extends IOException {
        InvalidUpdate(String reason) {
            super(reason);
        }
    }

    private static final class Release {
        final int versionCode;
        final String versionName;
        final long size;
        final String sha256;

        Release(int versionCode, String versionName, long size, String sha256) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.size = size;
            this.sha256 = sha256;
        }

        String payload(String packageName) {
            return packageName + "\n" + versionCode + "\n" + versionName + "\n" + size + "\n" + sha256 + "\n";
        }
    }
}
