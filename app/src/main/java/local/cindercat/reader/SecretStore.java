package local.cindercat.reader;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import org.json.*;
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

    synchronized JSONObject drive(JSONObject change) throws Exception {
        JSONObject config = get();
        if (config == null) throw new java.io.IOException("Connect first.");
        JSONObject drive = config.optJSONObject("drive");
        if (drive == null) drive = new JSONObject();
        for (String key : new String[]{"copies", "reading", "download"})
            if (change.has(key)) drive.put(key, change.get(key));
        JSONArray ids = change.optJSONArray("ids");
        if (ids != null && drive.has("id")) {
            JSONObject queue = drive.optJSONObject("queue");
            if (queue == null) queue = new JSONObject();
            for (int i = 0; i < ids.length(); i++) {
                String id = ids.getString(i);
                if (id.matches("[a-f0-9]{64}") && !drive.optBoolean("done-" + id))
                    queue.put(id, true);
            }
            drive.put("queue", queue);
        }
        if ("never".equals(drive.optString("copies"))) drive.remove("queue");
        save(config.put("drive", drive));
        return summary();
    }

    synchronized void receipt(JSONObject initial, JSONObject info, JSONObject receipt) throws Exception {
        JSONObject latest = get();
        if (latest == null || !latest.getString("username").equals(initial.getString("username"))
                || !latest.getString("server").equals(initial.getString("server"))) return;
        JSONObject drive = latest.optJSONObject("drive");
        if (drive == null) drive = new JSONObject();
        if (!drive.has("id")) drive.put("id", info.getString("id")).put("label", info.getString("label"));
        if (!drive.getString("id").equals(info.getString("id"))) return;
        JSONObject queue = drive.optJSONObject("queue");
        JSONObject saved = receipt.optJSONObject("saved");
        if (queue != null && saved != null && drive.getString("id").equals(receipt.optString("destination"))) {
            for (java.util.Iterator<String> it = saved.keys(); it.hasNext();) {
                String id = it.next();
                if (saved.optBoolean(id) && queue.has(id)) {
                    queue.remove(id);
                    drive.put("done-" + id, true);
                }
            }
        }
        save(latest.put("drive", drive));
    }

    void clear() { preferences.edit().remove("config").apply(); }

    void status(String message) {
        preferences.edit().putString("status", message).putLong("statusTime", System.currentTimeMillis()).apply();
    }

    JSONObject summary() throws Exception {
        JSONObject settings = get();
        return new JSONObject().put("configured", settings != null)
            .put("drive", settings == null ? null : settings.optJSONObject("drive"))
            .put("server", settings == null ? "" : settings.optString("server"))
            .put("username", settings == null ? "" : settings.optString("username"))
            .put("paired", settings != null && settings.optBoolean("paired"))
            .put("upload", settings != null && settings.optBoolean("upload"))
            .put("status", preferences.getString("status", "Reading sync is off."))
            .put("statusTime", preferences.getLong("statusTime", 0));
    }
}
