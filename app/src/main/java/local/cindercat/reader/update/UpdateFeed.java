package local.cindercat.reader.update;

import com.google.crypto.tink.subtle.Ed25519Verify;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.regex.Pattern;

final class UpdateFeed {
    static final String PAGE = "https://apps.cindercat.cc/cinderliber/";
    static final String PACKAGE = "local.cindercat.reader";
    static final String CERTIFICATE = "119eed6ea252d6bc4914225653549a7016666c3dd10cb1bb7dafa549b1ddc744";
    static final long MIN_REVISION = 1798234010L;
    static final long MAX_APK_BYTES = 64L * 1024 * 1024;
    private static final String KEY_ID = "782412ada35e3aa05e1e7afe85fa8405bbd94782f0778e38d1cb61a618fcf11e";
    private static final byte[] PUBLIC_KEY = Base64.getDecoder().decode("nVp5k0yxbX33Q2Vl/cUU0myS5TbOgEIvnoHDnmAOEFY=");
    private static final Pattern SDK = Pattern.compile("Android [0-9.]+ \\(API ([0-9]{1,3})\\)");

    record Release(String version, int code, String url, String hash, long bytes, String notes) {}
    record Result(long revision, String hash, Release release) {}

    static Result verify(byte[] body, byte[] signature, long lastRevision, String lastHash,
                         Instant now, int versionCode, int api, String[] supportedAbis) throws Exception {
        new Ed25519Verify(PUBLIC_KEY).verify(signature, body);
        JSONObject feed = new JSONObject(new String(body, StandardCharsets.UTF_8));
        JSONObject product = feed.getJSONObject("product");
        if (feed.getInt("schemaVersion") != 1 || !feed.getString("kind").equals("application")
                || !feed.getString("signingKeyId").equals(KEY_ID)
                || !product.getString("id").equals(PACKAGE) || !product.getString("slug").equals("cinderliber")
                || !product.getString("feedUrl").equals(PAGE + "releases.json")) {
            throw new IOException("Unexpected CinderLiber update feed");
        }
        Instant generated = Instant.parse(feed.getString("generatedAt"));
        Instant expires = Instant.parse(feed.getString("expiresAt"));
        if (generated.isAfter(now.plusSeconds(600)) || !expires.isAfter(now) || !expires.isAfter(generated)) {
            throw new IOException("CinderLiber update feed is outside its validity period");
        }
        long revision = feed.getLong("revision");
        String hash = Hashing.sha256(body);
        if (revision < MIN_REVISION || revision < lastRevision
                || (revision == lastRevision && !hash.equals(lastHash))) {
            throw new IOException("Older or conflicting CinderLiber update feed");
        }
        return new Result(revision, hash, select(feed.getJSONArray("releases"), versionCode, api, supportedAbis));
    }

    private static String notes(JSONObject entry) throws Exception {
        StringBuilder text = new StringBuilder();
        for (String field : new String[]{"warnings", "changelog"}) {
            JSONArray lines = entry.optJSONArray(field);
            if (lines == null) continue;
            for (int index = 0; index < lines.length() && text.length() < 2000; index++) {
                if (text.length() > 0) text.append("\n");
                if (field.equals("warnings")) text.append("Important: ");
                text.append(lines.getString(index));
            }
        }
        return text.toString();
    }

    static Release select(JSONArray releases, int installed, int api, String[] supportedAbis) throws Exception {
        Release best = null;
        for (int index = 0; index < releases.length(); index++) {
            JSONObject entry = releases.getJSONObject(index);
            int code = entry.getInt("versionCode");
            if (code <= installed || (best != null && code < best.code())
                    || !entry.getString("status").equals("active") || !entry.getString("channel").equals("stable")) {
                continue;
            }
            String version = entry.getString("version");
            if (!version.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) throw new IOException("Invalid update version");
            String filename = "cinderliber-" + version + "-code" + code + ".apk";
            String url = PAGE + "downloads/" + filename;
            JSONArray artifacts = entry.getJSONArray("artifacts");
            for (int i = 0; i < artifacts.length(); i++) {
                JSONObject artifact = artifacts.getJSONObject(i);
                if (!artifact.getString("kind").equals("installer")) continue;
                JSONObject platform = artifact.getJSONObject("platform");
                if (!platform.getString("system").equals("android")) continue;
                var minimum = SDK.matcher(platform.getString("minimumOs"));
                if (!minimum.matches()) throw new IOException("Invalid update Android version");
                if (Integer.parseInt(minimum.group(1)) > api || !hasAbi(platform.getJSONArray("architectures"), supportedAbis)) {
                    continue;
                }
                String hash = artifact.getString("sha256");
                long bytes = artifact.getLong("bytes");
                if (!filename.equals(artifact.getString("filename")) || !url.equals(artifact.getString("url"))
                        || !PACKAGE.equals(artifact.getString("applicationId"))
                        || !CERTIFICATE.equals(artifact.getString("signingCertificateSha256"))
                        || !hash.matches("[0-9a-f]{64}") || bytes < 1 || bytes > MAX_APK_BYTES) {
                    throw new IOException("CinderLiber update artifact is invalid");
                }
                Release compatible = new Release(version, code, url, hash, bytes, notes(entry));
                if (best != null && best.code() == code && !best.equals(compatible)) {
                    throw new IOException("Conflicting CinderLiber update artifacts");
                }
                best = compatible;
            }
        }
        return best;
    }

    private static boolean hasAbi(JSONArray architectures, String[] deviceAbis) throws Exception {
        for (int i = 0; i < architectures.length(); i++) {
            String abi = architectures.getString(i);
            if (abi.equals("universal") || Arrays.asList(deviceAbis).contains(abi)) return true;
        }
        return false;
    }
}
