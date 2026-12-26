package local.cindercat.reader;

import android.content.Context;
import android.util.Base64;
import android.util.Xml;
import okhttp3.*;
import org.json.*;
import org.xmlpull.v1.XmlPullParser;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

final class DavSync {
    // Existing installations share this collection. The display name is independent.
    private static final String FOLDER = "CinderCat Reader";
    private static final int MAX_STATE = 8 * 1024 * 1024;
    private static final Object SINGLE_SYNC = new Object();
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final MediaType XML = MediaType.get("application/xml; charset=utf-8");
    private static final OkHttpClient HTTP = new OkHttpClient.Builder().followRedirects(false)
        .followSslRedirects(false).connectTimeout(15, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS).build();

    private final Library library;
    private final SecretStore secrets;
    private final OkHttpClient http;
    DavSync(Context context) { this(context, HTTP); }
    DavSync(Context context, OkHttpClient http) {
        library = new Library(context);
        secrets = new SecretStore(context);
        this.http = http;
    }

    private static HttpUrl url(String raw) throws IOException {
        HttpUrl url = HttpUrl.parse(raw.trim());
        if (url == null || !url.isHttps() || !url.username().isEmpty() || !url.password().isEmpty() ||
                url.query() != null || url.fragment() != null) throw new IOException("Enter an HTTPS Nextcloud address without credentials.");
        return url;
    }

    static String normalize(String raw) throws IOException {
        String normalized = url(raw).toString();
        while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
        return normalized;
    }

    static JSONObject beginLogin(String input) throws Exception {
        String root = normalize(input);
        Request request = new Request.Builder().url(root + "/index.php/login/v2")
            .header("User-Agent", "CinderLiber/0.1").post(RequestBody.create(new byte[0], null)).build();
        try (Response response = HTTP.newCall(request).execute()) {
            require(response, 200);
            JSONObject info = new JSONObject(body(response, 64_000));
            requireOrigin(root, info.getString("login"));
            requireOrigin(root, info.getJSONObject("poll").getString("endpoint"));
            return info;
        }
    }

    private static void requireOrigin(String expected, String actual) throws IOException {
        HttpUrl a = url(expected), b = url(actual);
        if (!a.host().equals(b.host()) || a.port() != b.port()) throw new IOException("Nextcloud returned a different sign-in server.");
    }

    static JSONObject pollLogin(String root, JSONObject poll) throws Exception {
        String endpoint = poll.getString("endpoint");
        requireOrigin(root, endpoint);
        Request req = new Request.Builder().url(endpoint)
            .post(new FormBody.Builder().add("token", poll.getString("token")).build()).build();
        try (Response response = HTTP.newCall(req).execute()) {
            if (response.code() == 404) return null;
            require(response, 200);
            JSONObject data = new JSONObject(body(response, 64_000));
            requireOrigin(root, data.getString("server"));
            return new JSONObject().put("server", root).put("username", data.getString("loginName"))
                .put("password", data.getString("appPassword")).put("upload", false);
        }
    }

    private static String body(Response response, int limit) throws IOException {
        if (response.body() == null) throw new IOException("Nextcloud returned an empty response.");
        try (InputStream stream = response.body().byteStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16384];
            for (int n; (n = stream.read(buffer)) != -1;) {
                if (out.size() + n > limit) throw new IOException("Nextcloud response is too large.");
                out.write(buffer, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static void require(Response response, int... codes) throws IOException {
        for (int code : codes) if (response.code() == code) return;
        if (response.code() == 401 || response.code() == 403)
            throw new IOException("Nextcloud denied access. Check your app password and folder permissions.");
        throw new IOException("Nextcloud returned HTTP " + response.code() + ".");
    }

    void connect(JSONObject config) throws Exception {
        config.put("server", normalize(config.getString("server")));
        String user = config.getString("username");
        if (user.isBlank() || user.contains("/") || user.contains(":") || config.getString("password").isBlank())
            throw new IOException("Enter your Nextcloud username and app password.");
        Session session = new Session(config);
        session.ensureFolder();
        secrets.save(config);
        secrets.status("Nextcloud connected.");
    }

    void sync() throws Exception {
        synchronized (SINGLE_SYNC) {
            JSONObject config = secrets.get();
            if (config == null) return;
            try {
                Session session = new Session(config);
                session.ensureFolder();
                JSONObject drive = config.optJSONObject("drive");
                if (drive == null) drive = new JSONObject();
                String mode = drive.optString("reading", "cloud");
                boolean local = "local".equals(mode);
                JSONObject snapshot = library.read();
                JSONObject own = new JSONObject();
                JSONObject named = new JSONObject();
                for (Iterator<String> it = snapshot.keys(); it.hasNext();) {
                    String key = it.next();
                    JSONObject record = snapshot.getJSONObject(key);
                    if (local && readingKey(key)) continue;
                    if (library.author().equals(record.optString("device")))
                        (Library.namedKey(key) ? named : own).put(key, record);
                }
                String stateName = "state-" + library.author() + ".json";
                String readersName = "readers-" + library.author() + ".json";
                if (own.length() > 0)
                    session.publish(stateName, local, new JSONObject().put("version", 1).put("records", own));
                JSONObject readers = library.readers.names();
                if (readers.length() > 0 || named.length() > 0)
                    session.publish(readersName, local, new JSONObject().put("version", 1).put("readers", readers).put("records", named));
                Set<String> names = session.entries();
                for (String name : names) {
                    if (!name.matches("(state|readers)-[a-f0-9-]{36}\\.json")
                            || name.equals(stateName) || name.equals(readersName)) continue;
                    try (Response response = session.request("GET", name, null, null)) {
                        if (response.code() == 404) continue;
                        require(response, 200);
                        JSONObject data = new JSONObject(body(response, MAX_STATE));
                        if (data.optInt("version") != 1) continue;
                        if (local) filterReading(data.getJSONObject("records"), false);
                        if (name.startsWith("readers-")) {
                            library.readers.merge(data.optJSONObject("readers"));
                            library.mergeNamed(data.getJSONObject("records"));
                        } else {
                            library.merge(data.getJSONObject("records"));
                        }
                    }
                }
                boolean foldersRefreshed = true;
                if (names.contains("folders.json")) {
                    try (Response response = session.request("GET", "folders.json", null, null)) {
                        require(response, 200);
                        library.saveFolders(new JSONObject(body(response, MAX_STATE)));
                    } catch (IOException | JSONException error) {
                        foldersRefreshed = false;
                    }
                }
                JSONObject info = names.contains("drive-info.json") ? session.fetch("drive-info.json") : new JSONObject();
                boolean paired = info.optInt("version") == 1 && info.optString("id").matches("[a-f0-9-]{36}");
                boolean active = paired && info.getString("id").equals(drive.optString("id"));
                JSONObject queue = active ? drive.optJSONObject("queue") : null;
                JSONObject copies = new JSONObject();
                if (config.optBoolean("upload") || queue != null || drive.optBoolean("download")) {
                    JSONArray books = library.list().getJSONArray("books");
                    for (int i = 0; i < books.length(); i++) {
                        JSONObject book = books.getJSONObject(i);
                        String id = book.getString("id"), name = "book-" + id;
                        if (!book.optBoolean("local")) {
                            if (drive.optBoolean("download") && names.contains(name) && !snapshot.has("book:" + id)) download(id);
                            continue;
                        }
                        if (queue != null && queue.has(id)) {
                            String title = book.optString("title").trim();
                            String author = book.optString("author").trim();
                            String format = book.getString("format");
                            String filename = title.isEmpty() ? book.optString("filename", "Book." + format)
                                : title + (author.isEmpty() ? "" : " (" + author + ")") + "." + format;
                            copies.put(id, new JSONObject().put("filename", filename)
                                .put("format", book.getString("format")).put("bytes", library.bookFile(id).length()));
                        } else if (!config.optBoolean("upload")) continue;
                        if (names.contains(name)) continue;
                        try (Response response = session.request("PUT", name,
                                RequestBody.create(library.bookFile(id), MediaType.get("application/octet-stream")),
                                Map.of("If-None-Match", "*"))) {
                            require(response, 200, 201, 204, 412);
                        }
                    }
                }
                if (paired) {
                    String author = library.author();
                    JSONObject receipt = session.fetch("drive-saved-" + author + ".json");
                    if (active) {
                        JSONObject request = new JSONObject().put("version", 1).put("destination", drive.getString("id"))
                            .put("books", copies).put("start", UUID.randomUUID().toString());
                        if ("drive".equals(mode)) {
                            JSONObject reading = library.read();
                            filterReading(reading, true);
                            request.put("reading", reading).put("readingRevision", System.currentTimeMillis());
                        }
                        session.publish("drive-" + author + ".json", false, request);
                    }
                    secrets.receipt(config, info, receipt);
                }
                secrets.status(foldersRefreshed ? "Synced with Nextcloud."
                    : "Reading data synced. Showing the last available shelves.");
            } catch (Exception error) {
                secrets.status(error instanceof IOException ? error.getMessage() : "Nextcloud sync could not finish.");
                throw error;
            }
        }
    }

    void download(String id) throws Exception {
        library.bookFile(id);
        JSONObject config = secrets.get();
        if (config == null) throw new IOException("Connect Nextcloud to download this book.");
        try (Response response = new Session(config).request("GET", "book-" + id, null, null)) {
            if (response.code() == 404) throw new IOException("Use Import to add the same file, or enable book uploads on a device that has it.");
            require(response, 200);
            if (response.body() == null) throw new IOException("Nextcloud returned an empty book.");
            try (InputStream stream = response.body().byteStream()) { library.saveBook(stream, id); }
        }
    }

    static void filterReading(JSONObject records, boolean keepReading) {
        for (Iterator<String> it = records.keys(); it.hasNext();)
            if (readingKey(it.next()) != keepReading) it.remove();
    }

    static boolean readingKey(String key) {
        String suffix = Library.namedKey(key) ? key.substring(44) : key;
        return suffix.startsWith("progress:") || suffix.startsWith("mark:");
    }

    private final class Session {
        private final HttpUrl folder;
        private final String auth;

        Session(JSONObject config) throws Exception {
            folder = url(config.getString("server")).newBuilder().addPathSegments("remote.php/dav/files")
                .addPathSegment(config.getString("username")).addPathSegment(FOLDER).build();
            auth = "Basic " + Base64.encodeToString((config.getString("username") + ":" +
                config.getString("password")).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        }

        Response request(String method, String filename, RequestBody data, Map<String, String> headers) throws Exception {
            HttpUrl requestUrl = filename == null ? folder : folder.newBuilder().addPathSegment(filename).build();
            Request.Builder request = new Request.Builder().url(requestUrl).method(method, data)
                .header("Authorization", auth).header("Cache-Control", "no-cache, no-store");
            if (headers != null) headers.forEach(request::header);
            return http.newCall(request.build()).execute();
        }

        void ensureFolder() throws Exception {
            try (Response response = request("MKCOL", null, null, null)) { require(response, 201, 405); }
            try (Response response = propfind("0")) { require(response, 207); }
        }

        Response propfind(String depth) throws Exception {
            var request = RequestBody.create("<?xml version=\"1.0\"?><d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/></d:prop></d:propfind>", XML);
            return request("PROPFIND", null, request, Map.of("Depth", depth));
        }

        Set<String> entries() throws Exception {
            try (Response response = propfind("1")) {
                require(response, 207);
                XmlPullParser xml = Xml.newPullParser();
                xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
                xml.setInput(new StringReader(body(response, MAX_STATE)));
                Set<String> names = new HashSet<>();
                while (xml.next() != XmlPullParser.END_DOCUMENT) {
                    if (xml.getEventType() != XmlPullParser.START_TAG || !"DAV:".equals(xml.getNamespace())
                            || !"href".equals(xml.getName())) continue;
                    String path = URI.create(xml.nextText()).getPath();
                    if (path != null) names.add(path.substring(path.lastIndexOf('/') + 1));
                }
                return names;
            }
        }

        JSONObject fetch(String name) throws Exception {
            try (Response response = request("GET", name, null, null)) {
                require(response, 200, 404);
                return response.code() == 404 ? new JSONObject() : new JSONObject(body(response, MAX_STATE));
            }
        }

        void publish(String name, boolean local, JSONObject payload) throws Exception {
            // Preserve prior shared positions when publishing unrelated changes in device-only mode.
            if (local) {
                JSONObject previous = fetch(name).optJSONObject("records");
                if (previous != null) for (Iterator<String> it = previous.keys(); it.hasNext();) {
                    String key = it.next();
                    if (readingKey(key)) payload.getJSONObject("records").put(key, previous.get(key));
                }
            }
            String serialized = payload.toString();
            if (serialized.getBytes(StandardCharsets.UTF_8).length > MAX_STATE) throw new IOException("Reading state exceeds the current sync limit.");
            try (Response response = request("GET", name, null, null)) {
                require(response, 200, 404);
                if (response.code() == 200 && serialized.equals(body(response, MAX_STATE))) return;
            }
            try (Response response = request("PUT", name, RequestBody.create(serialized, JSON), null)) {
                require(response, 200, 201, 204);
            }
        }
    }
}
