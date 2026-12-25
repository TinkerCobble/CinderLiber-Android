package local.cindercat.reader.update;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import local.cindercat.reader.BuildConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.security.MessageDigest;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HttpsURLConnection;

public final class UpdateClient {
    private static final Object FEED_STATE = new Object();

    private UpdateClient() {}

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("cinderliber_updates", Context.MODE_PRIVATE);
    }

    static UpdateFeed.Release check(Context context) throws Exception {
        if (!UpdateFeed.PACKAGE.equals(context.getPackageName())) return null;
        for (int attempt = 0; ; attempt++) {
            byte[] body = read(UpdateFeed.PAGE + "releases.json", 2_000_000);
            byte[] signature = read(UpdateFeed.PAGE + "releases.json.sig", 64);
            try {
                synchronized (FEED_STATE) {
                    SharedPreferences prefs = preferences(context);
                    UpdateFeed.Result verified = UpdateFeed.verify(body, signature,
                            prefs.getLong("revision", 0), prefs.getString("feed_hash", ""), Instant.now(),
                            BuildConfig.VERSION_CODE, Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS);
                    if (!prefs.edit().putLong("revision", verified.revision())
                            .putString("feed_hash", verified.hash()).commit()) {
                        throw new IOException("Could not record the verified release revision");
                    }
                    return verified.release();
                }
            } catch (GeneralSecurityException error) {
                if (attempt == 1) throw error;
            }
        }
    }

    static File directory(Context context) {
        return new File(context.getCacheDir(), "updates");
    }

    static File download(Context context, UpdateFeed.Release release, AtomicBoolean cancelled) throws Exception {
        File directory = directory(context);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Update cache unavailable");
        }
        File[] stale = directory.listFiles(file -> file.getName().matches("cinderliber-[0-9]+\\.apk")
                && file.lastModified() < System.currentTimeMillis() - 86400_000L);
        if (stale != null) for (File file : stale) file.delete();

        File apk = File.createTempFile("cinderliber-", ".apk", directory);
        HttpsURLConnection connection = null;
        boolean verified = false;
        try {
            connection = connect(release.url());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long bytes = 0;
            try (InputStream input = connection.getInputStream(); FileOutputStream out = new FileOutputStream(apk)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    bytes += read;
                    if (cancelled.get() || bytes > release.bytes()) throw new IOException("Update download stopped");
                    digest.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                }
                out.getFD().sync();
            }
            if (cancelled.get() || bytes != release.bytes() || !release.hash().equals(Hashing.hex(digest.digest()))) {
                throw new IOException("Update checksum did not match");
            }
            verifyArchive(context, apk, release);
            verified = true;
            return apk;
        } finally {
            if (connection != null) connection.disconnect();
            if (!verified) apk.delete();
        }
    }

    @SuppressWarnings("deprecation")
    private static void verifyArchive(Context context, File file, UpdateFeed.Release release) throws Exception {
        // Older Android archive parsers collect certificates only when GET_SIGNATURES is set.
        int flags = PackageManager.GET_SIGNATURES;
        if (Build.VERSION.SDK_INT >= 28) flags |= PackageManager.GET_SIGNING_CERTIFICATES;
        PackageInfo apk = context.getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(), flags);
        if (apk == null || !context.getPackageName().equals(apk.packageName)
                || !release.version().equals(apk.versionName)
                || (Build.VERSION.SDK_INT >= 28 ? apk.getLongVersionCode() : apk.versionCode) != release.code()
                || apk.applicationInfo == null || apk.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT) {
            throw new IOException("Update package, version or Android compatibility does not match");
        }
        Signature[] signers = Build.VERSION.SDK_INT >= 28 && apk.signingInfo != null
                ? apk.signingInfo.getApkContentsSigners() : apk.signatures;
        if (signers == null || signers.length != 1
                || !UpdateFeed.CERTIFICATE.equals(Hashing.sha256(signers[0].toByteArray()))) {
            throw new IOException("Update package signer does not match CinderLiber");
        }
    }

    private static byte[] read(String url, int maxBytes) throws IOException {
        HttpsURLConnection connection = connect(url);
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (out.size() + count > maxBytes) throw new IOException("Update response is too large");
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        } finally {
            connection.disconnect();
        }
    }

    private static HttpsURLConnection connect(String url) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(url).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("User-Agent", "CinderLiber-Updates/1");
        connection.setRequestProperty("Cache-Control", "no-cache");
        try {
            if (connection.getResponseCode() == 200) return connection;
            throw new IOException("CinderLiber update server is unavailable");
        } catch (IOException error) {
            connection.disconnect();
            throw error;
        }
    }
}
