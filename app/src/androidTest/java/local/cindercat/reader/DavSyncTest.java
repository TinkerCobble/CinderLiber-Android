package local.cindercat.reader;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.*;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class DavSyncTest {
    private static final String BOOK = "1".repeat(64);
    private static final String MARK_A = "mark:" + BOOK + ":11111111-1111-4111-8111-111111111111";
    private static final String MARK_B = "mark:" + BOOK + ":22222222-2222-4222-8222-222222222222";
    private static final String PROGRESS = "progress:" + BOOK;

    @Test public void deviceOnlyFiltersReadingForEveryProfile() throws Exception {
        String id = "a".repeat(64);
        String reader = "reader:" + java.util.UUID.randomUUID() + ":";
        JSONObject records = new JSONObject().put("book:" + id, 1)
            .put("progress:" + id, 2).put(reader + "mark:" + id + ":" + java.util.UUID.randomUUID(), 3)
            .put(reader + "list:" + java.util.UUID.randomUUID(), 4);
        JSONObject reading = new JSONObject(records.toString());
        DavSync.filterReading(records, false);
        DavSync.filterReading(reading, true);
        assertEquals(2, records.length());
        assertEquals(2, reading.length());
        assertTrue(records.has("book:" + id));
        assertTrue(reading.has("progress:" + id));
    }

    @Test public void movingBookmarkOnlyReplacesSameReadersBookmarkForThatBook() throws Exception {
        var device = new Device(InstrumentationRegistry.getInstrumentation().getTargetContext());
        var library = new Library(device);
        String reader = java.util.UUID.randomUUID().toString();
        String prefix = "mark:" + "a".repeat(64) + ":";
        String old = prefix + java.util.UUID.randomUUID();
        String other = old.replace("a".repeat(64), "b".repeat(64));
        String note = prefix + java.util.UUID.randomUUID();
        String next = prefix + java.util.UUID.randomUUID();
        JSONObject mark = new JSONObject().put("type", "bookmark").put("cfi", "first");
        library.put(reader, old, mark);
        library.put(old, mark);
        library.put(reader, other, mark);
        library.put(reader, note, new JSONObject().put("type", "highlight").put("note", "keep"));
        assertEquals(1, library.put(reader, next, new JSONObject().put("type", "bookmark").put("cfi", "second")).length());
        String extra = prefix + java.util.UUID.randomUUID();
        assertEquals(0, library.put(reader, extra, mark, true).length());
        JSONObject state = library.read();
        String scope = "reader:" + reader + ":";
        assertFalse(state.getJSONObject(scope + extra).getJSONObject("value").optBoolean("deleted"));
        assertTrue(state.getJSONObject(scope + old).getJSONObject("value").getBoolean("deleted"));
        for (String retained : new String[]{old, scope + other, scope + note, scope + next})
            assertFalse(state.getJSONObject(retained).getJSONObject("value").optBoolean("deleted"));
        assertEquals("keep", state.getJSONObject(scope + note).getJSONObject("value").getString("note"));
        assertEquals(2, library.put(reader, prefix + java.util.UUID.randomUUID(), mark, false).length());
    }

    @Test public void syncsIndependentMarksProgressDeletionAndVerifiedBookFiles() throws Exception {
        var parent = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Device phone = new Device(parent);
        Device tablet = new Device(parent);
        var cert = new HeldCertificate.Builder().addSubjectAlternativeName("localhost").build();
        var serverTls = new HandshakeCertificates.Builder().heldCertificate(cert).build();
        var clientTls = new HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate()).build();
        var files = new ConcurrentHashMap<String, byte[]>();
        try (var server = new MockWebServer()) {
            server.useHttps(serverTls.sslSocketFactory(), false);
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    var auth = request.getHeader("Authorization");
                    if (!"Basic cWE6Zml4dHVyZQ==".equals(auth)) return status(401);
                    String path = request.getPath();
                    if (path == null || !path.startsWith("/remote.php/dav/files/qa/CinderCat%20Reader")) return status(404);
                    String tail = path.substring(path.lastIndexOf('/') + 1);
                    return switch (request.getMethod()) {
                        case "MKCOL" -> status(201);
                        case "PROPFIND" -> {
                            StringBuilder xml = new StringBuilder("<d:multistatus xmlns:d=\"DAV:\">");
                            if ("1".equals(request.getHeader("Depth"))) for (String name : files.keySet()) {
                                xml.append("<d:response><d:href>").append(path).append('/').append(name)
                                    .append("</d:href></d:response>");
                            }
                            yield status(207).setBody(xml.append("</d:multistatus>").toString());
                        }
                        case "GET" -> files.containsKey(tail)
                            ? status(200).setBody(new okio.Buffer().write(files.get(tail))) : status(404);
                        case "PUT" -> {
                            files.put(tail, request.getBody().readByteArray());
                            yield status(201);
                        }
                        default -> status(405);
                    };
                }
            });
            server.start();
            OkHttpClient client = new OkHttpClient.Builder()
                .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager()).build();
            var syncPhone = new DavSync(phone, client);
            var syncTablet = new DavSync(tablet, client);
            JSONObject config = new JSONObject().put("server", server.url("/").toString())
                .put("username", "qa").put("password", "fixture").put("upload", false);
            syncPhone.connect(new JSONObject(config.toString()).put("upload", true));
            syncTablet.connect(config);
            var a = new Library(phone);
            var b = new Library(tablet);
            assertNotEquals(a.author(), b.author());

            a.put(MARK_A, new JSONObject().put("type", "highlight").put("note", "phone"));
            a.put(PROGRESS, new JSONObject().put("fraction", .35));
            b.put(MARK_B, new JSONObject().put("type", "bookmark"));
            byte[] bookBytes = "Local QA book bytes".getBytes(StandardCharsets.UTF_8);
            String book = a.saveBook(new ByteArrayInputStream(bookBytes), null);
            a.put("book:" + book, new JSONObject().put("title", "QA book").put("format", "txt"));
            syncPhone.sync();
            syncTablet.sync();
            syncPhone.sync();

            assertEquals("phone", b.value(MARK_A).getString("note"));
            assertEquals("bookmark", a.value(MARK_B).getString("type"));
            assertEquals(.35, b.value(PROGRESS).getDouble("fraction"), .001);
            assertFalse(b.bookFile(book).exists());
            syncTablet.download(book);
            try (var in = new java.io.DataInputStream(new FileInputStream(b.bookFile(book)))) {
                byte[] actual = new byte[bookBytes.length];
                in.readFully(actual);
                assertEquals(-1, in.read());
                assertArrayEquals(bookBytes, actual);
            }

            b.put(MARK_A, new JSONObject().put("deleted", true));
            b.put(PROGRESS, new JSONObject().put("fraction", .68));
            syncTablet.sync();
            syncPhone.sync();
            assertTrue(a.value(MARK_A).getBoolean("deleted"));
            assertEquals(.68, a.value(PROGRESS).getDouble("fraction"), .001);
            assertEquals("bookmark", b.value(MARK_B).getString("type"));

            files.put("folders.json", new JSONObject().put("version", 1)
                .put("paths", new JSONObject().put(book, new JSONArray()
                    .put(new JSONArray().put("Reference").put("Chemistry"))
                    .put(new JSONArray().put("Favorites").put("Science"))))
                .toString().getBytes(StandardCharsets.UTF_8));
            syncPhone.sync();
            syncTablet.sync();
            assertEquals(2, a.list().getJSONObject("folders").getJSONArray(book).length());
            assertEquals("Chemistry", b.list().getJSONObject("folders").getJSONArray(book).getJSONArray(0).getString(1));
            assertTrue(a.bookFile(book).exists());
            assertTrue(b.bookFile(book).exists());
            assertEquals(.68, a.value(PROGRESS).getDouble("fraction"), .001);

            files.put("folders.json", new JSONObject().put("version", 1)
                .put("paths", new JSONObject().put(book, new JSONArray().put(new JSONArray().put("Study").put("Chemistry"))))
                .toString().getBytes(StandardCharsets.UTF_8));
            syncTablet.sync();
            assertEquals("Study", new Library(tablet).list().getJSONObject("folders").getJSONArray(book).getJSONArray(0).getString(0));
            files.put("folders.json", "{broken".getBytes(StandardCharsets.UTF_8));
            syncTablet.sync();
            files.remove("folders.json");
            syncTablet.sync();
            assertEquals("Study", b.list().getJSONObject("folders").getJSONArray(book).getJSONArray(0).getString(0));
            assertEquals(.68, b.value(PROGRESS).getDouble("fraction"), .001);
            assertTrue(b.bookFile(book).exists());

            a.readers.addAndSelect("Reader One");
            String first = a.readers.active();
            a.put(first, MARK_A, new JSONObject().put("type", "bookmark").put("note", "first reader"));
            a.put(first, PROGRESS, new JSONObject().put("fraction", .25));
            a.readers.addAndSelect("Reader Two");
            String second = a.readers.active();
            assertNotEquals(first, second);
            assertEquals(second, new Library(phone).readers.active());
            assertEquals(0, a.list().getJSONObject("reading").length());
            assertEquals(book, a.list().getJSONArray("books").getJSONObject(0).getString("id"));
            a.restore(second, new JSONObject().put(PROGRESS, a.backup(first).getJSONObject(PROGRESS)));
            a.put(second, PROGRESS, new JSONObject().put("fraction", .80));
            assertFalse(a.backup(second).has(MARK_A));

            syncPhone.sync();
            syncTablet.sync();
            assertEquals(3, b.readers.choices().length());
            assertEquals(.68, b.list().getJSONObject("reading").getJSONObject(PROGRESS).getDouble("fraction"), .001);
            b.readers.select(second);
            assertEquals(.80, b.list().getJSONObject("reading").getJSONObject(PROGRESS).getDouble("fraction"), .001);
            assertFalse(b.list().getJSONObject("reading").has(MARK_A));
            b.readers.addAndSelect(" reader one ");
            assertEquals(first, b.readers.active());
            assertEquals(.25, b.list().getJSONObject("reading").getJSONObject(PROGRESS).getDouble("fraction"), .001);
            assertEquals("first reader", b.list().getJSONObject("reading").getJSONObject(MARK_A).getString("note"));
            var legacyPayload = new JSONObject(new String(files.get("state-" + a.author() + ".json"), StandardCharsets.UTF_8));
            assertFalse(legacyPayload.getJSONObject("records").has("reader:" + first + ":" + MARK_A));

            String invalid = "2".repeat(64);
            files.put("book-" + invalid, bookBytes);
            try {
                syncTablet.download(invalid);
                fail("Corrupted download was accepted");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("integrity"));
            }
            assertFalse(b.bookFile(invalid).exists());
        } finally {
            phone.clean();
            tablet.clean();
        }
    }

    private static MockResponse status(int code) { return new MockResponse().setResponseCode(code); }

    private static final class Device extends ContextWrapper {
        private final File directory;
        private final String prefix = "qa_" + UUID.randomUUID();
        Device(Context context) {
            super(context);
            directory = new File(context.getCacheDir(), prefix);
            if (!directory.mkdir()) throw new IllegalStateException("Cannot create fixture directory");
        }
        @Override public Context getApplicationContext() { return this; }
        @Override public File getFilesDir() { return directory; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            return super.getSharedPreferences(prefix + "_" + name, mode);
        }
        void clean() {
            for (String name : List.of("device", "sync", "readers")) super.deleteSharedPreferences(prefix + "_" + name);
            deleteFixture(directory);
        }
        private static void deleteFixture(File file) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteFixture(child);
            file.delete();
        }
    }
}
