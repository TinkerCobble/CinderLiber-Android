package local.cindercat.reader;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

final class SecretStore {
    private final android.content.SharedPreferences preferences;
    private static final String ALIAS = "cindercat.reader.nextcloud";

    SecretStore(Context context) { preferences = context.getSharedPreferences("sync", 0); }

    private SecretKey getKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return (SecretKey) ks.getKey(ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    synchronized void save(JSONObject settings) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getKey());
        String iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
        String ciphertext = Base64.encodeToString(cipher.doFinal(settings.toString().getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        if (!preferences.edit().putString("config", iv + "." + ciphertext).commit()) throw new java.io.IOException("Could not save sync credentials.");
    }

    synchronized JSONObject get() throws Exception {
        String raw = preferences.getString("config", "");
        if (raw.isEmpty()) return null;
        String[] parts = raw.split("\\.", 2);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getKey(), new GCMParameterSpec(128, Base64.decode(parts[0], Base64.DEFAULT)));
        return new JSONObject(new String(cipher.doFinal(Base64.decode(parts[1], Base64.DEFAULT)), StandardCharsets.UTF_8));
    }

    void clear() { preferences.edit().remove("config").apply(); }

    void status(String message) {
        preferences.edit().putString("status", message).putLong("statusTime", System.currentTimeMillis()).apply();
    }

    JSONObject summary() throws Exception {
        JSONObject settings = get();
        return new JSONObject().put("configured", settings != null)
            .put("server", settings == null ? "" : settings.optString("server"))
            .put("username", settings == null ? "" : settings.optString("username"))
            .put("paired", settings != null && settings.optBoolean("paired"))
            .put("upload", settings != null && settings.optBoolean("upload"))
            .put("status", preferences.getString("status", "Reading sync is off."))
            .put("statusTime", preferences.getLong("statusTime", 0));
    }
}
