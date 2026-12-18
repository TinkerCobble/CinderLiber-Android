package local.cindercat.reader;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.util.Arrays;
import javax.crypto.Cipher;
import org.json.JSONObject;

final class DevicePairing {
    private static final String ALIAS = "local.cindercat.reader.device-pairing.v1";

    private static KeyStore store() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }

    static synchronized JSONObject request() throws Exception {
        KeyStore store = store();
        if (!store.containsAlias(ALIAS)) {
            var keys = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            keys.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(3072).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                .setDigests(KeyProperties.DIGEST_SHA1).build());
            keys.generateKeyPair();
            store = store();
        }
        byte[] publicKey = store.getCertificate(ALIAS).getPublicKey().getEncoded();
        return new JSONObject().put("format", "cinderliber-device-request").put("version", 1)
            .put("fingerprint", fingerprint(publicKey)).put("publicKey", Base64.encodeToString(publicKey, Base64.NO_WRAP));
    }

    static JSONObject open(JSONObject envelope, String expectedServer) throws Exception {
        if (!"cinderliber-device-pairing".equals(envelope.optString("format")) || envelope.optInt("version") != 1)
            throw new IOException("Choose a CinderLiber device pairing file.");
        KeyStore store = store();
        if (!store.containsAlias(ALIAS)) throw new IOException("Create a device request on this device first.");
        byte[] publicKey = store.getCertificate(ALIAS).getPublicKey().getEncoded();
        if (!fingerprint(publicKey).equals(envelope.optString("fingerprint")))
            throw new IOException("This pairing file was made for another device.");
        byte[] plaintext;
        try {
            var cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding");
            cipher.init(Cipher.DECRYPT_MODE, (PrivateKey) store.getKey(ALIAS, null));
            plaintext = cipher.doFinal(Base64.decode(envelope.getString("encrypted"), Base64.DEFAULT));
        } catch (Exception badCiphertext) {
            throw new IOException("This pairing file could not be opened.");
        }
        try {
            JSONObject payload = new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
            String server = DavSync.normalize(payload.optString("server"));
            if (!server.equals(DavSync.normalize(expectedServer)))
                throw new IOException("This pairing file belongs to a different Nextcloud server.");
            String username = payload.optString("username");
            if (!username.matches("[A-Za-z0-9_.@+-]{1,128}")
                    || !payload.optString("password").matches("[A-Za-z0-9-]{20,80}"))
                throw new IOException("This pairing file does not contain a valid reader connection.");
            return new JSONObject().put("server", server).put("username", username)
                .put("password", payload.getString("password")).put("paired", true).put("upload", false);
        } catch (org.json.JSONException malformed) {
            throw new IOException("This pairing file does not contain a CinderCat reader connection.");
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private static String fingerprint(byte[] publicKey) throws Exception {
        var result = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(publicKey)) {
            result.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return result.toString();
    }
}
