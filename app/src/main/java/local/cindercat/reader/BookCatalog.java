package local.cindercat.reader;

import android.util.Xml;
import okhttp3.*;
import org.json.*;
import org.xmlpull.v1.XmlPullParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

final class BookCatalog {
    private static final OkHttpClient HTTP = new OkHttpClient.Builder().followRedirects(false)
        .followSslRedirects(false).connectTimeout(12, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build();
    private static final String ATOM = "http://www.w3.org/2005/Atom";
    private final Library library;
    BookCatalog(Library library) { this.library = library; }

    private static HttpUrl https(String value) throws IOException {
        HttpUrl url = HttpUrl.parse(value);
        if (url == null || !url.isHttps() || !url.username().isEmpty() || !url.password().isEmpty())
            throw new IOException("Enter an HTTPS catalog address without a username or password.");
        return url;
    }

    JSONObject browse(String value) throws Exception {
        HttpUrl address = https(value);
        try (Response response = HTTP.newCall(new Request.Builder().url(address)
                .header("Accept", "application/atom+xml, application/opds+json, application/json").build()).execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("The catalog returned HTTP " + response.code() + ".");
            String payload = readCatalog(response);
            JSONObject parsed = payload.trim().startsWith("{") ? json(payload, address) : atom(payload, address);
            return parsed.put("url", address.toString());
        }
    }

    private static String readCatalog(Response response) throws IOException {
        try (var in = response.body().byteStream(); var out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16384];
            for (int n; (n = in.read(buffer)) != -1;) {
                if (out.size() + n > 4 * 1024 * 1024) throw new IOException("This catalog page is too large.");
                out.write(buffer, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static String cleanHref(HttpUrl base, String href) {
        HttpUrl link = base.resolve(href);
        if (link == null || !link.isHttps() || !link.username().isEmpty() || !link.password().isEmpty()) return "";
        return link.toString();
    }

    private static JSONObject item(String label, String href, String mime, boolean navigation, String author) throws JSONException {
        return new JSONObject().put("title", label).put("href", href).put("mime", mime)
            .put("navigation", navigation).put("author", author);
    }

    private static String type(String mime) {
        return switch (mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT)) {
            case "application/epub+zip" -> "epub";
            case "application/pdf" -> "pdf";
            case "application/x-mobipocket-ebook" -> "mobi";
            case "application/vnd.comicbook+zip", "application/x-cbz" -> "cbz";
            case "application/x-fictionbook+xml" -> "fb2";
            case "text/plain" -> "txt";
            default -> "";
        };
    }

    private static JSONArray links(JSONObject object) { JSONArray links = object.optJSONArray("links"); return links == null ? new JSONArray() : links; }
    private static JSONArray array(JSONObject object, String key) { JSONArray list = object.optJSONArray(key); return list == null ? new JSONArray() : list; }

    private static boolean relation(JSONObject object, String name) {
        Object rel = object.opt("rel");
        if (rel instanceof JSONArray list) {
            for (int i = 0; i < list.length(); i++) if (relationMatches(list.optString(i), name)) return true;
            return false;
        }
        return relationMatches(String.valueOf(rel), name);
    }

    private static boolean relationMatches(String rel, String name) {
        return rel.equals(name) || rel.endsWith("/" + name) || rel.contains("/" + name + "/");
    }

    private static JSONObject json(String payload, HttpUrl base) throws Exception {
        JSONObject feed = new JSONObject(payload);
        String title = feed.optJSONObject("metadata") == null ? "Catalog" : feed.getJSONObject("metadata").optString("title", "Catalog");
        JSONArray result = new JSONArray();
        List<JSONObject> groups = new ArrayList<>();
        groups.add(feed);
        for (int i = 0; i < array(feed, "groups").length(); i++) {
            JSONObject group = feed.getJSONArray("groups").optJSONObject(i);
            if (group != null) groups.add(group);
        }
        String next = "";
        for (int i = 0; i < links(feed).length(); i++) {
            JSONObject link = links(feed).optJSONObject(i);
            if (link != null && relation(link, "next")) next = cleanHref(base, link.optString("href"));
        }
        for (JSONObject group : groups) {
            for (int i = 0; i < array(group, "navigation").length() && result.length() < 250; i++) {
                JSONObject link = group.getJSONArray("navigation").optJSONObject(i);
                if (link == null) continue;
                String href = cleanHref(base, link.optString("href"));
                if (!href.isEmpty()) result.put(item(link.optString("title", "Catalog"), href, link.optString("type"), true, ""));
            }
            for (int i = 0; i < array(group, "publications").length() && result.length() < 250; i++) {
                JSONObject publication = group.getJSONArray("publications").optJSONObject(i);
                if (publication == null || publication.optJSONObject("metadata") == null) continue;
                JSONObject metadata = publication.getJSONObject("metadata");
                for (int j = 0; j < links(publication).length(); j++) {
                    JSONObject link = links(publication).optJSONObject(j);
                    if (link == null || !relation(link, "acquisition")) continue;
                    String mime = link.optString("type");
                    String href = cleanHref(base, link.optString("href"));
                    if (href.isEmpty() || type(mime).isEmpty()) continue;
                    result.put(item(metadata.optString("title", "Book"), href, mime, false, ""));
                    break;
                }
            }
        }
        return new JSONObject().put("title", title).put("items", result).put("next", next);
    }

    private static JSONObject atom(String payload, HttpUrl base) throws Exception {
        XmlPullParser parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        parser.setInput(new StringReader(payload));
        JSONArray items = new JSONArray();
        String title = "Catalog", next = "";
        JSONObject entry = null;
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            String name = parser.getName();
            if (!ATOM.equals(parser.getNamespace())) continue;
            if (parser.getEventType() == XmlPullParser.START_TAG) {
                if ("entry".equals(name)) entry = new JSONObject().put("title", "Book");
                else if ("title".equals(name)) {
                    String value = parser.nextText();
                    if (entry != null) entry.put("title", value);
                    else title = value;
                } else if ("name".equals(name) && entry != null) entry.put("author", parser.nextText());
                else if ("link".equals(name)) {
                    String href = parser.getAttributeValue(null, "href");
                    String rel = Optional.ofNullable(parser.getAttributeValue(null, "rel")).orElse("");
                    String mime = Optional.ofNullable(parser.getAttributeValue(null, "type")).orElse("");
                    if (href == null || (href = cleanHref(base, href)).isEmpty()) continue;
                    if (entry == null && "next".equals(rel)) next = href;
                    if (entry == null || entry.has("href")) continue;
                    boolean navigation = mime.contains("atom+xml") && (rel.isEmpty() || rel.equals("subsection") || rel.equals("alternate"));
                    if (navigation || (relationMatches(rel, "acquisition") && !type(mime).isEmpty()))
                        entry.put("href", href).put("mime", mime).put("navigation", navigation);
                }
            } else if (parser.getEventType() == XmlPullParser.END_TAG && "entry".equals(name)) {
                if (entry != null && entry.has("href") && items.length() < 250) items.put(entry);
                entry = null;
            }
        }
        return new JSONObject().put("title", title).put("items", items).put("next", next);
    }

    JSONObject download(JSONObject item) throws Exception {
        HttpUrl address = https(item.getString("href"));
        String type = type(item.optString("mime"));
        if (type.isEmpty()) throw new IOException("This catalog format is unsupported.");
        try (Response response = HTTP.newCall(new Request.Builder().url(address).build()).execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("The book server returned HTTP " + response.code() + ".");
            String id = library.saveBook(response.body().byteStream(), null);
            JSONObject existing = library.value("book:" + id);
            if (existing == null || existing.optBoolean("removed")) {
                String title = item.optString("title", "Catalog book");
                library.put("book:" + id, new JSONObject().put("title", title).put("filename", title + "." + type)
                    .put("author", item.optString("author")).put("format", type).put("added", System.currentTimeMillis()));
            }
            return new JSONObject().put("id", id).put("library", library.list());
        }
    }
}
