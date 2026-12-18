package local.cindercat.reader;

import android.util.Base64;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.Cipher;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class DevicePairingTest {
    private static final String SERVER = "https://reader.example.test/nextcloud";
    @Test public void onlyTheRequestedDeviceCanOpenThePairingFile() throws Exception {
        JSONObject request = DevicePairing.request();
        byte[] spki = Base64.decode(request.getString("publicKey"), Base64.DEFAULT);
        assertEquals(request.getString("fingerprint"), DevicePairing.request().getString("fingerprint"));
        var publicKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(spki));
        var payload = new JSONObject().put("server", SERVER).put("username", "reader-fixture")
            .put("password", "fixture-only-12345678-abcdef");
        var cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, publicKey);
        byte[] encrypted = cipher.doFinal(payload.toString().getBytes(StandardCharsets.UTF_8));
        var envelope = new JSONObject().put("format", "cinderliber-device-pairing").put("version", 1)
            .put("fingerprint", request.getString("fingerprint"))
            .put("encrypted", Base64.encodeToString(encrypted, Base64.NO_WRAP));
        JSONObject settings = DevicePairing.open(envelope, SERVER + "/");
        assertEquals(SERVER, settings.getString("server"));
        assertTrue(settings.getBoolean("paired"));
        assertFalse(settings.getBoolean("upload"));
        assertEquals(payload.getString("password"), settings.getString("password"));

        try {
            DevicePairing.open(envelope, "https://different.example.test");
            fail("A valid pairing file must not connect to an unconfirmed server");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("different Nextcloud server"));
        }
        envelope.put("fingerprint", "0".repeat(64));
        try {
            DevicePairing.open(envelope, SERVER);
            fail("Wrong-device pairing should fail");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("another device"));
        }
    }
}
