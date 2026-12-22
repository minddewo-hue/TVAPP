package com.familytv.player;

import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONObject;

final class AppUpdater {
    private static final String TAG = "FamilyTvUpdate";
    private static final String FALLBACK_ORIGIN = BuildConfig.UPDATE_ORIGIN;
    private static final long MAX_APK = 80L * 1024 * 1024;
    private static final long AUTO_CHECK_INTERVAL_MS = 30L * 60 * 1000;
    private static final Executor WORKER = Executors.newSingleThreadExecutor();
    private static volatile WeakReference<AppUpdater> activeInstance = new WeakReference<>(null);

    private final PlayerActivity activity;
    private final Handler scheduler = new Handler(Looper.getMainLooper());
    private final Runnable autoCheckTask = new Runnable() {
        @Override
        public void run() {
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
    private Release pendingRelease;

    AppUpdater(PlayerActivity activity) {
        this.activity = activity;
        activeInstance = new WeakReference<>(this);
    }

    private String updateOrigin() {
        String base = activity.serverBaseUrl();
        if (base != null && !base.trim().isEmpty()) {
            return base.trim().replaceAll("/+$", "");
        }
        return FALLBACK_ORIGIN == null ? "" : FALLBACK_ORIGIN.trim().replaceAll("/+$", "");
    }

    private String updateChannel() {
        String channel = BuildConfig.UPDATE_CHANNEL;
        if (channel != null && !channel.trim().isEmpty()) {
            return channel.trim();
        }
        return activity.getPackageName().endsWith(".test") ? "family-tv-phone" : "family-tv";
    }

    private String updateRoot() {
        return "/updates/" + updateChannel() + "/";
    }

    void check(boolean manual) {
        String origin = updateOrigin();
        if (origin.isEmpty() || closed || busy || waitingForPermission || installReady
                || (prompt != null && prompt.isShowing())) {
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
                    if (activity.hasWindowFocus()) {
                        offer(result);
                    } else {
                        pendingRelease = result;
                    }
                }
            });
        });
    }

    void windowFocused() {
        if (!closed && pendingRelease != null) {
            Release release = pendingRelease;
            pendingRelease = null;
            activity.getWindow().getDecorView().post(() -> {
                if (!closed && activity.hasWindowFocus()) {
                    offer(release);
                } else if (!closed) {
                    pendingRelease = release;
                }
            });
        }
    }

    void resume() {
        activeInstance = new WeakReference<>(this);
        scheduler.removeCallbacks(autoCheckTask);
        scheduler.postDelayed(autoCheckTask, AUTO_CHECK_INTERVAL_MS);
        if (waitingForPermission) {
            waitingForPermission = false;
            if (Build.VERSION.SDK_INT < 26 || activity.getPackageManager().canRequestPackageInstalls()) {
                launchInstaller();
            } else {
                installReady = false;
                toast(R.string.update_permission);
            }
        }
    }

    void close() {
        closed = true;
        scheduler.removeCallbacks(autoCheckTask);
        if (prompt != null && prompt.isShowing()) {
            prompt.dismiss();
        }
        AppUpdater current = activeInstance.get();
        if (current == this) {
            activeInstance = new WeakReference<>(null);
        }
    }

    private void offer(Release release) {
        if (prompt != null && prompt.isShowing()) return;
        promptedVersionCode = release.versionCode;
        AlertDialog dialog = new AlertDialog.Builder(activity)
            .setTitle(R.string.update_available)
            .setMessage(activity.getString(R.string.update_summary, release.versionName))
            .setNegativeButton(R.string.update_later, null)
            .setPositiveButton(R.string.update_install, (d, which) -> {
                d.dismiss();
                download(release);
            })
            .create();
        prompt = dialog;
        activity.showTrackedDialog(dialog, () -> {
            if (prompt == dialog) prompt = null;
        });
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
                    activity.startActivity(new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
                    return;
                } catch (android.content.ActivityNotFoundException unavailable) {
                    waitingForPermission = false;
                }
            }
            installReady = false;
            activity.unlockForSystemFlow();
            toast(R.string.update_installing);
            if (commitSession()) {
                Log.i(TAG, "Committed package session for update");
                return;
            }
            Log.w(TAG, "Package session rejected; falling back to system installer");
            launchSystemInstallerFallback();
        } catch (RuntimeException error) {
            waitingForPermission = false;
            installReady = false;
            Log.w(TAG, "Could not open system installer", error);
            showError(R.string.update_installer_failed);
        }
    }

    void launchSystemInstallerFallback() {
        if (closed || activity.isFinishing()) return;
        File staged = UpdateFileProvider.apk(activity.getCacheDir());
        if (!staged.isFile() || staged.length() <= 0) {
            showError(R.string.update_installer_failed);
            return;
        }
        try {
            Uri updateUri = UpdateFileProvider.uri(activity);
            activity.unlockForSystemFlow();
            Intent install = new Intent(Intent.ACTION_INSTALL_PACKAGE);
            install.setDataAndType(updateUri, UpdateFileProvider.MIME);
            install.setClipData(ClipData.newRawUri("Family TV update", updateUri));
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                activity.startActivity(install);
            } catch (android.content.ActivityNotFoundException unavailable) {
                install.setAction(Intent.ACTION_VIEW);
                activity.startActivity(install);
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "Fallback system installer failed", error);
            showError(R.string.update_installer_failed);
        }
    }

    private boolean commitSession() {
        PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
        int sessionId = -1;
        PackageInstaller.Session session = null;
        boolean committed = false;
        try {
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            if (Build.VERSION.SDK_INT >= 26) {
                params.setInstallReason(PackageManager.INSTALL_REASON_UNKNOWN);
            }
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            }
            params.setAppPackageName(activity.getPackageName());
            sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            File staged = UpdateFileProvider.apk(activity.getCacheDir());
            try (OutputStream output = session.openWrite("family-tv.apk", 0, staged.length());
                 InputStream input = new FileInputStream(staged)) {
                byte[] buffer = new byte[16384];
                for (int count; (count = input.read(buffer)) != -1;) {
                    output.write(buffer, 0, count);
                }
                session.fsync(output);
            }
            session.commit(pendingStatusIntent(sessionId));
            committed = true;
            Log.i(TAG, "Package session " + sessionId + " committed");
            return true;
        } catch (Exception error) {
            Log.w(TAG, "Package session install failed", error);
            if (!committed) {
                if (session != null) {
                    try {
                        session.abandon();
                    } catch (RuntimeException ignored) {
                    }
                } else if (sessionId >= 0) {
                    try {
                        installer.abandonSession(sessionId);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            return false;
        } finally {
            if (session != null) {
                try {
                    session.close();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private IntentSender pendingStatusIntent(int sessionId) {
        Intent status = new Intent(activity.getPackageName() + ".UPDATE_INSTALLED");
        status.setComponent(new ComponentName(activity, InstallStatusReceiver.class));
        status.putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            // Explicit component + mutable flag is required on Android 12-15 so PackageInstaller
            // can attach EXTRA_STATUS, EXTRA_STATUS_MESSAGE, and EXTRA_INTENT.
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        return PendingIntent.getBroadcast(activity, sessionId, status, flags).getIntentSender();
    }

    /** Receives the commit result of the PackageInstaller session. */
    public static final class InstallStatusReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent == null
                ? PackageInstaller.STATUS_FAILURE
                : intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = extractConfirmIntent(intent);
                if (confirm != null) {
                    PlayerActivity.allowSystemFlowStatic();
                    AppUpdater active = activeInstance.get();
                    if (active != null) {
                        active.activity.runOnUiThread(active.activity::unlockForSystemFlow);
                    }
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        context.startActivity(confirm);
                        return;
                    } catch (RuntimeException error) {
                        Log.w(TAG, "Could not launch user confirmation activity", error);
                    }
                }
                fallbackOrNotifyFailure(context, status, "Pending user action could not be opened");
                return;
            }
            if (status == PackageInstaller.STATUS_SUCCESS) {
                Toast.makeText(context, R.string.update_installed, Toast.LENGTH_LONG).show();
                return;
            }
            String msg = intent == null ? "" : intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Log.w(TAG, "Install status " + status + ": " + msg);
            if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                return;
            }
            fallbackOrNotifyFailure(context, status, msg);
        }

        @SuppressWarnings("deprecation")
        private static Intent extractConfirmIntent(Intent intent) {
            if (intent == null) return null;
            if (Build.VERSION.SDK_INT >= 33) {
                return intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            }
            return intent.getParcelableExtra(Intent.EXTRA_INTENT);
        }

        private static void fallbackOrNotifyFailure(Context context, int status, String detail) {
            AppUpdater active = activeInstance.get();
            if (active != null && !active.closed) {
                active.activity.runOnUiThread(() -> {
                    if (status == PackageInstaller.STATUS_FAILURE_BLOCKED
                            || status == PackageInstaller.STATUS_FAILURE) {
                        active.launchSystemInstallerFallback();
                    } else {
                        active.showError(R.string.update_installer_failed);
                    }
                });
            } else {
                Toast.makeText(context, R.string.update_installer_failed, Toast.LENGTH_LONG).show();
            }
        }
    }

    private Release readRelease(String origin) throws Exception {
        Request req = new Request.Builder()
            .url(origin + updateRoot() + "version.json")
            .header("Accept-Encoding", "identity")
            .get()
            .build();
        OkHttpClient client = HttpClients.noRedirectClient().newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build();
        try (Response response = client.newCall(req).execute()) {
            if (response.code() != 200) {
                throw new IOException("Update endpoint returned HTTP " + response.code());
            }
            ResponseBody responseBody = response.body();
            if (responseBody == null) throw new IOException("Empty manifest");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream input = responseBody.byteStream()) {
                byte[] buffer = new byte[2048];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (body.size() + count > 8192) throw new IOException("Manifest too large");
                    body.write(buffer, 0, count);
                }
            }
            JSONObject json = new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8));
            Release release = new Release(
                json.getInt("versionCode"),
                json.getString("versionName"),
                json.getLong("size"),
                json.getString("sha256"));
            if (release.versionCode <= 0
                    || !release.versionName.matches("[0-9]+(?:\\.[0-9]+){1,3}(?:-[A-Za-z0-9.]+)?")
                    || release.size <= 0
                    || release.size > MAX_APK
                    || !release.sha256.matches("[0-9a-f]{64}")) {
                throw new IOException("Invalid release");
            }
            PackageInfo installed = installedPackageInfo();
            java.security.Signature verifier = java.security.Signature.getInstance("SHA256withRSA");
            verifier.initVerify(CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(extractSingleSignerBytes(installed))).getPublicKey());
            verifier.update(release.payload(activity.getPackageName()).getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(Base64.decode(json.getString("signature"), Base64.NO_WRAP))) {
                throw new InvalidUpdate("签名证书不一致，请先卸载旧版再安装新版");
            }
            long currentCode = Build.VERSION.SDK_INT >= 28
                ? installed.getLongVersionCode()
                : legacyVersionCode(installed);
            return release.versionCode > currentCode ? release : null;
        }
    }

    private void stage(Release release) throws Exception {
        File destination = UpdateFileProvider.apk(activity.getCacheDir());
        File directory = destination.getParentFile();
        if (directory != null && !directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Update directory unavailable");
        }
        File partial = new File(directory, "download.part.apk");
        String apkUrl = updateOrigin() + updateRoot() + updateChannel() + "-" + release.versionCode + ".apk";
        Request req = new Request.Builder()
            .url(apkUrl)
            .header("Accept-Encoding", "identity")
            .get()
            .build();
        OkHttpClient client = HttpClients.noRedirectClient().newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build();
        try (Response response = client.newCall(req).execute()) {
            if (response.code() != 200) {
                throw new IOException("Update APK endpoint returned HTTP " + response.code());
            }
            ResponseBody responseBody = response.body();
            if (responseBody == null) throw new IOException("Empty APK body");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream input = responseBody.byteStream();
                 FileOutputStream output = new FileOutputStream(partial)) {
                byte[] buffer = new byte[16384];
                for (int count; (count = input.read(buffer)) != -1;) {
                    total += count;
                    if (total > release.size) {
                        throw new InvalidUpdate("APK larger than signed size");
                    }
                    digest.update(buffer, 0, count);
                    output.write(buffer, 0, count);
                }
                output.flush();
                output.getFD().sync();
            }
            if (total != release.size || !MessageDigest.isEqual(digest.digest(), decodeHex(release.sha256))) {
                throw new InvalidUpdate("APK hash or size differs from signed manifest");
            }
            if (Build.VERSION.SDK_INT >= 26) {
                java.nio.file.Files.move(
                    partial.toPath(),
                    destination.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } else {
                if (destination.exists() && !partial.renameTo(destination)) {
                    destination.delete();
                    if (!partial.renameTo(destination)) {
                        throw new IOException("Could not stage update");
                    }
                } else if (!destination.exists() && !partial.renameTo(destination)) {
                    throw new IOException("Could not stage update");
                }
            }
        } finally {
            if (partial.exists()) {
                partial.delete();
            }
        }
    }

    private static byte[] decodeHex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    @SuppressWarnings("deprecation")
    private PackageInfo installedPackageInfo() throws PackageManager.NameNotFoundException {
        PackageManager pm = activity.getPackageManager();
        String pkg = activity.getPackageName();
        if (Build.VERSION.SDK_INT >= 28) {
            return pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
        }
        return pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
    }

    @SuppressWarnings("deprecation")
    private static long legacyVersionCode(PackageInfo info) {
        return info.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static byte[] extractSingleSignerBytes(PackageInfo info) throws IOException {
        if (Build.VERSION.SDK_INT >= 28) {
            SigningInfo signingInfo = info.signingInfo;
            if (signingInfo == null || signingInfo.hasMultipleSigners()) {
                throw new IOException("Expected single APK signer");
            }
            Signature[] signers = signingInfo.getApkContentsSigners();
            if (signers == null || signers.length == 0) {
                signers = signingInfo.getSigningCertificateHistory();
            }
            if (signers == null || signers.length < 1) {
                throw new IOException("Missing APK signing certificate");
            }
            return signers[0].toByteArray();
        }
        if (info.signatures == null || info.signatures.length != 1) {
            throw new IOException("Expected one signer");
        }
        return info.signatures[0].toByteArray();
    }

    private void toast(int text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }

    private void showError(int text) {
        if (closed || activity.isFinishing()) return;
        AlertDialog dialog = new AlertDialog.Builder(activity)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .create();
        prompt = dialog;
        activity.showTrackedDialog(dialog, () -> {
            if (prompt == dialog) prompt = null;
        });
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
