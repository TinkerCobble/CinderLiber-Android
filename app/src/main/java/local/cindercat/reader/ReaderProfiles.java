package local.cindercat.reader;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

final class ReaderProfiles {
    static final String DEFAULT = "default";
    static final String DEFAULT_NAME = "My reading";
    static final Pattern ID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final int MAX_READERS = 64;
    private final SharedPreferences preferences;

    ReaderProfiles(Context context) {
        preferences = context.getSharedPreferences("readers", Context.MODE_PRIVATE);
    }

    String active() { return preferences.getString("active", DEFAULT); }

    JSONObject names() throws JSONException {
        return new JSONObject(preferences.getString("names", "{}"));
    }

    JSONArray choices() throws JSONException {
        JSONObject names = names();
        JSONArray result = new JSONArray().put(new JSONObject().put("id", DEFAULT).put("name", DEFAULT_NAME));
        for (var ids = names.keys(); ids.hasNext();) {
            String id = ids.next();
            result.put(new JSONObject().put("id", id).put("name", names.getString(id)));
        }
        return result;
    }

    void addAndSelect(String input) throws IOException, JSONException {
        String name = cleanName(input);
        String id = idFor(name);
        synchronized (Library.LOCK) {
            JSONObject names = names();
            if (!names.has(id)) {
                if (names.length() >= MAX_READERS) throw new IOException("This library already has the maximum number of readers.");
                names.put(id, name);
            }
            commit(preferences.edit().putString("names", names.toString()).putString("active", id));
        }
    }

    void select(String id) throws IOException, JSONException {
        synchronized (Library.LOCK) {
            if (!DEFAULT.equals(id) && !names().has(id)) throw new IOException("Choose a reader from the list.");
            commit(preferences.edit().putString("active", id));
        }
    }

    void merge(JSONObject incoming) throws IOException, JSONException {
        if (incoming == null) return;
        synchronized (Library.LOCK) {
            JSONObject names = names();
            int before = names.length();
            for (var ids = incoming.keys(); ids.hasNext() && names.length() < MAX_READERS;) {
                String id = ids.next();
                if (names.has(id) || !ID.matcher(id).matches()) continue;
                Object value = incoming.opt(id);
                if (!(value instanceof String raw)) continue;
                String name;
                try { name = cleanName(raw); }
                catch (IOException invalid) { continue; }
                if (idFor(name).equals(id)) names.put(id, name);
            }
            if (names.length() != before) commit(preferences.edit().putString("names", names.toString()));
        }
    }

    private static String cleanName(String input) throws IOException {
        String name = Normalizer.normalize(input, Normalizer.Form.NFKC).trim();
        if (name.isBlank() || name.length() > 40 || name.equalsIgnoreCase(DEFAULT_NAME)
                || name.codePoints().anyMatch(Character::isISOControl))
            throw new IOException("Choose a reader name between 1 and 40 characters. “My reading” is already reserved.");
        return name;
    }

    private static String idFor(String name) {
        return UUID.nameUUIDFromBytes(name.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static void commit(SharedPreferences.Editor edit) throws IOException {
        if (!edit.commit()) throw new IOException("Could not save reader choices.");
    }
}
