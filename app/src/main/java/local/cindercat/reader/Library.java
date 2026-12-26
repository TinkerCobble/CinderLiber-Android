package local.cindercat.reader;

import android.content.Context;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.AtomicFile;
import org.json.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

final class Library {
    static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    static final Set<String> FORMATS = Set.of("epub","pdf","mobi","azw","azw3","fb2","fbz","cbz","zip","txt","md","docx","odt","rtf","cbr","cb7");
    static final long MAX_BOOK = 384L * 1024 * 1024;
    static final Object LOCK = new Object();
    private final Context context;
    private final File files;
    private final AtomicFile state;
    private final AtomicFile folders;
    private final String author;
    final ReaderProfiles readers;

    Library(Context context) {
        this.context = context.getApplicationContext();
        files = new File(this.context.getFilesDir(), "books");
        files.mkdirs();
        state = new AtomicFile(new File(this.context.getFilesDir(), "reader.json"));
        folders = new AtomicFile(new File(this.context.getFilesDir(), "library-folders.json"));
        readers = new ReaderProfiles(this.context);
        synchronized (LOCK) {
            var p = this.context.getSharedPreferences("device", 0);
            String id = p.getString("id", "");
            if (id.isEmpty()) {
                id = UUID.randomUUID().toString();
                if (!p.edit().putString("id", id).commit()) throw new IllegalStateException("Could not save device ID.");
            }
            author = id;
        }
    }

    String author() { return author; }

    File bookFile(String id) {
        if (!HASH.matcher(id).matches()) throw new IllegalArgumentException("Invalid book ID.");
        return new File(files, id);
    }

    JSONObject read() throws Exception {
        synchronized (LOCK) {
            if (!state.getBaseFile().exists()) return new JSONObject();
            return new JSONObject(new String(state.readFully(), java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private void write(JSONObject value) throws IOException {
        FileOutputStream out = state.startWrite();
        try {
            out.write(value.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            state.finishWrite(out);
        } catch (IOException e) {
            state.failWrite(out);
            throw e;
        }
    }

    JSONObject value(String key) throws Exception {
        JSONObject record = read().optJSONObject(key);
        return record == null ? null : record.optJSONObject("value");
    }

    private void set(JSONObject state, String key, JSONObject value) throws JSONException {
        long prior = state.optJSONObject(key) == null ? 0 : state.getJSONObject(key).optLong("t");
        long timestamp = Math.max(System.currentTimeMillis(), prior + 1);
        state.put(key, new JSONObject().put("t", timestamp).put("device", author).put("value", value));
    }

    void put(String key, JSONObject value) throws Exception {
        put(ReaderProfiles.DEFAULT, key, value);
    }

    JSONArray put(String reader, String key, JSONObject value) throws Exception {
        return put(reader, key, value, false);
    }

    JSONArray put(String reader, String key, JSONObject value, boolean multiple) throws Exception {
        if (!valid(key) || value.toString().length() > 32_000) throw new IOException("Invalid reading record.");
        synchronized (LOCK) {
            JSONObject snapshot = read();
            String target = storageKey(reader, key);
            JSONArray removed = new JSONArray();
            if (!multiple && key.startsWith("mark:") && "bookmark".equals(value.optString("type")) && !value.optBoolean("deleted")) {
                // Keep tombstones so the old position also disappears on the next sync.
                String prefix = target.substring(0, target.lastIndexOf(':') + 1);
                for (Iterator<String> it = snapshot.keys(); it.hasNext();) {
                    String other = it.next();
                    if (other.equals(target) || !other.startsWith(prefix)) continue;
                    JSONObject prior = snapshot.getJSONObject(other).getJSONObject("value");
                    if (prior.optBoolean("deleted") || !"bookmark".equals(prior.optString("type"))) continue;
                    set(snapshot, other, new JSONObject(prior.toString()).put("deleted", true));
                    removed.put(other.substring(other.lastIndexOf(':') + 1));
                }
            }
            set(snapshot, target, value);
            write(snapshot);
            return removed;
        }
    }

    boolean merge(JSONObject incoming) throws Exception {
        return merge(incoming, true, false);
    }

    boolean mergeNamed(JSONObject incoming) throws Exception {
        return merge(incoming, false, true);
    }

    private boolean merge(JSONObject incoming, boolean legacy, boolean named) throws Exception {
        synchronized (LOCK) {
            JSONObject snapshot = read();
            boolean changed = false;
            for (Iterator<String> keys = incoming.keys(); keys.hasNext();) {
                String key = keys.next();
                JSONObject next = incoming.optJSONObject(key);
                if (!(legacy && valid(key) || named && namedKey(key)) || next == null || next.optJSONObject("value") == null) continue;
                long t = next.optLong("t");
                String device = next.optString("device");
                if (t <= 0 || t > System.currentTimeMillis() + 86_400_000L || device.length() != 36) continue;
                JSONObject prior = snapshot.optJSONObject(key);
                if (prior == null || t > prior.optLong("t") ||
                    (t == prior.optLong("t") && device.compareTo(prior.optString("device")) > 0)) {
                    snapshot.put(key, next);
                    changed = true;
                }
            }
            if (changed) write(snapshot);
            return changed;
        }
    }

    private static boolean valid(String key) {
        return key.matches("(book|progress|notebook|shelf):[a-f0-9]{64}|list:[a-f0-9-]{36}|mark:[a-f0-9]{64}:[a-f0-9-]{36}");
    }

    static boolean namedKey(String key) {
        if (!key.startsWith("reader:") || key.length() <= 44 || key.charAt(43) != ':') return false;
        String reading = key.substring(44);
        return ReaderProfiles.ID.matcher(key.substring(7, 43)).matches()
            && !reading.startsWith("book:") && valid(reading);
    }

    private static String storageKey(String reader, String key) {
        if (ReaderProfiles.DEFAULT.equals(reader) || key.startsWith("book:")) return key;
        if (!ReaderProfiles.ID.matcher(reader).matches()) throw new IllegalArgumentException("Invalid reader.");
        return "reader:" + reader + ":" + key;
    }

    JSONObject backup(String reader) throws Exception {
        String prefix = "reader:" + reader + ":";
        boolean legacy = ReaderProfiles.DEFAULT.equals(reader);
        JSONObject snapshot = read();
        JSONObject selected = new JSONObject();
        for (var keys = snapshot.keys(); keys.hasNext();) {
            String key = keys.next();
            if (key.startsWith("book:") || (legacy && valid(key))) selected.put(key, snapshot.getJSONObject(key));
            else if (!legacy && key.startsWith(prefix) && namedKey(key))
                selected.put(key.substring(prefix.length()), snapshot.getJSONObject(key));
        }
        return selected;
    }

    void restore(String reader, JSONObject records) throws Exception {
        JSONObject incoming = new JSONObject();
        for (var keys = records.keys(); keys.hasNext();) {
            String key = keys.next();
            if (!valid(key)) continue;
            incoming.put(storageKey(reader, key), records.get(key));
        }
        merge(incoming, true, true);
    }

    JSONObject list() throws Exception {
        String reader = readers.active();
        JSONObject snapshot = backup(reader);
        JSONArray books = new JSONArray();
        JSONObject reading = new JSONObject();
        for (Iterator<String> it = snapshot.keys(); it.hasNext();) {
            String key = it.next();
            JSONObject data = snapshot.getJSONObject(key).getJSONObject("value");
            if (key.startsWith("book:")) {
                String id = key.substring(5);
                if (!data.optBoolean("removed")) {
                    data.put("id", id).put("local", bookFile(id).isFile());
                    books.put(data);
                }
            } else {
                reading.put(key, data);
            }
        }
        return new JSONObject().put("books", books).put("reading", reading)
            .put("folders", readFolders())
            .put("reader", reader).put("readers", readers.choices());
    }

    private JSONObject readFolders() throws Exception {
        synchronized (LOCK) {
            if (!folders.getBaseFile().exists()) return new JSONObject();
            return new JSONObject(new String(folders.readFully(), java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    void saveFolders(JSONObject manifest) throws Exception {
        JSONObject paths = manifest.optJSONObject("paths");
        if (manifest.optInt("version") != 1 || paths == null) throw new IOException("Invalid Nextcloud folder list.");
        for (var keys = paths.keys(); keys.hasNext();) {
            String id = keys.next();
            JSONArray locations = paths.optJSONArray(id);
            if (!HASH.matcher(id).matches() || locations == null || locations.length() == 0)
                throw new IOException("Invalid book in the Nextcloud folder list.");
            for (int i = 0; i < locations.length(); i++) {
                JSONArray path = locations.optJSONArray(i);
                if (path == null || path.length() > 20) throw new IOException("Invalid Nextcloud folder path.");
                for (int j = 0; j < path.length(); j++) {
                    Object part = path.get(j);
                    if (!(part instanceof String name) || name.isBlank() || name.length() > 255
                            || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0
                            || name.indexOf('\\') >= 0 || name.indexOf(0) >= 0)
                        throw new IOException("Invalid Nextcloud folder name.");
                }
            }
        }
        synchronized (LOCK) {
            byte[] data = paths.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (folders.getBaseFile().exists() && Arrays.equals(folders.readFully(), data)) return;
            FileOutputStream out = folders.startWrite();
            try {
                out.write(data);
                folders.finishWrite(out);
            } catch (IOException error) {
                folders.failWrite(out);
                throw error;
            }
        }
    }

    JSONObject importBook(Uri uri) throws Exception {
        if (!"content".equals(uri.getScheme())) throw new IOException("Select a file in Android Files.");
        String name = "";
        try (var cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
        }
        if (name == null) name = "";
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (!FORMATS.contains(ext)) throw new IOException("This file type is not supported.");
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("Android could not open the file.");
            String id = saveBook(input, null);
            JSONObject previous = value("book:" + id);
            if (previous == null || previous.optBoolean("removed")) {
                JSONObject book = new JSONObject().put("filename", name)
                    .put("title", name.substring(0, dot)).put("format", ext)
                    .put("added", System.currentTimeMillis());
                put("book:" + id, book);
            }
            return new JSONObject().put("id", id).put("library", list());
        }
    }

    String saveBook(InputStream input, String expectedId) throws Exception {
        File temporary = File.createTempFile("import-", ".part", files);
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (FileOutputStream stream = new FileOutputStream(temporary)) {
                byte[] bytes = new byte[65536];
                for (int n; (n = input.read(bytes)) != -1;) {
                    total += n;
                    if (total > MAX_BOOK) throw new IOException("Files over 384 MB are unsupported.");
                    hash.update(bytes, 0, n);
                    stream.write(bytes, 0, n);
                }
                stream.getFD().sync();
            }
            if (total == 0) throw new IOException("The book is empty.");
            StringBuilder digest = new StringBuilder(64);
            for (byte b : hash.digest()) digest.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
            String id = digest.toString();
            if (expectedId != null && !expectedId.equals(id)) throw new IOException("Downloaded book failed its integrity check.");
            synchronized (LOCK) {
                File target = bookFile(id);
                if (!target.isFile() && !temporary.renameTo(target)) throw new IOException("Could not save the book.");
            }
            return id;
        } finally {
            temporary.delete();
        }
    }

    void saveCover(String id, byte[] data) throws IOException {
        if (data.length > 384_000) throw new IOException("Cover is too large.");
        AtomicFile target = new AtomicFile(coverFile(id));
        FileOutputStream out = target.startWrite();
        try {
            out.write(data);
            target.finishWrite(out);
        } catch (IOException e) {
            target.failWrite(out);
            throw e;
        }
    }

    File coverFile(String id) {
        return new File(files, bookFile(id).getName() + ".jpg");
    }
}
