package local.cindercat.reader.update;

import org.json.JSONObject;
import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import static org.junit.Assert.*;

public final class UpdateFeedTest {
    private static final String[] ABI = {"arm64-v8a"};

    private byte[] fixture(String name) throws Exception {
        try (var stream = getClass().getResourceAsStream("/cinderliber/" + name)) {
            return stream.readAllBytes();
        }
    }

    @Test public void acceptsAuthenticUpgradeAndRejectsReplayTamperingAndExpiry() throws Exception {
        byte[] body = fixture("releases.json");
        byte[] signature = fixture("releases.json.sig");
        Instant now = Instant.parse(new JSONObject(new String(body, StandardCharsets.UTF_8)).getString("generatedAt"));
        var verified = UpdateFeed.verify(body, signature, 0, "", now, 14, 26, ABI);
        assertEquals(15, verified.release().code());
        assertNull(UpdateFeed.verify(body, signature, verified.revision(), verified.hash(), now, 15, 36, ABI).release());
        assertThrows(Exception.class, () -> UpdateFeed.verify(body, signature, verified.revision()+1, "", now, 14, 36, ABI));
        assertThrows(Exception.class, () -> UpdateFeed.verify(body, signature, verified.revision(), "other", now, 14, 36, ABI));
        assertThrows(Exception.class, () -> UpdateFeed.verify(body, signature, 0, "", now.plusSeconds(86400L * 365), 14, 36, ABI));
        body[1] ^= 1;
        assertThrows(Exception.class, () -> UpdateFeed.verify(body, signature, 0, "", now, 14, 36, ABI));
    }

    @Test public void rejectsSubstitutedDownloadOrSigner() throws Exception {
        var data = new JSONObject(new String(fixture("releases.json"), StandardCharsets.UTF_8));
        var releases = data.getJSONArray("releases");
        var entry = releases.getJSONObject(0);
        var artifact = entry.getJSONArray("artifacts").getJSONObject(0);
        String url = artifact.getString("url");
        artifact.put("url", "https://example.org/repack.apk");
        assertThrows(Exception.class, () -> UpdateFeed.select(releases, 14, 36, ABI));
        artifact.put("url", url).put("signingCertificateSha256", "0".repeat(64));
        assertThrows(Exception.class, () -> UpdateFeed.select(releases, 14, 36, ABI));
        entry.put("status", "revoked");
        assertNull(UpdateFeed.select(releases, 14, 36, ABI));
    }
}
