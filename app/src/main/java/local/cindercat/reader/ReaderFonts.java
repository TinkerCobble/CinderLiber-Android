package local.cindercat.reader;

import android.content.Context;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.AtomicFile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONObject;

final class ReaderFonts {
    private final Context context;
    private final File directory;
    private final AtomicFile metadata;

    ReaderFonts(Context context) {
        this.context = context.getApplicationContext();
        directory = new File(context.getFilesDir(), "fonts");
        metadata = new AtomicFile(new File(context.getFilesDir(), "fonts.json"));
    }

    private JSONObject read() throws Exception {
        return metadata.getBaseFile().isFile()
            ? new JSONObject(new String(metadata.readFully(), StandardCharsets.UTF_8)) : new JSONObject();
    }

    synchronized JSONArray list() throws Exception {
        JSONObject all = read();
        var result = new JSONArray();
        for (Iterator<String> it = all.keys(); it.hasNext();) result.put(all.getJSONObject(it.next()));
        return result;
    }

    synchronized JSONObject importFont(Uri uri) throws Exception {
        String name = "Imported font";
        try (var cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
        }
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Could not create font storage.");
        File partial = File.createTempFile("font-", ".tmp", directory);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            int total = 0;
            String mime;
            try (var input = context.getContentResolver().openInputStream(uri);
                 var output = new FileOutputStream(partial)) {
                if (input == null) throw new IOException("Android could not open the font file.");
                byte[] signature = new byte[4];
                new DataInputStream(input).readFully(signature);
                mime = mime(signature);
                if (mime == null) throw new IOException("Choose a TTF, OTF, WOFF, or WOFF2 font.");
                output.write(signature);
                digest.update(signature);
                total = signature.length;
                byte[] buffer = new byte[8192];
                for (int n; (n = input.read(buffer)) != -1;) {
                    total += n;
                    if (total > 12 * 1024 * 1024) throw new IOException("Fonts are limited to 12 MB.");
                    output.write(buffer, 0, n);
                    digest.update(buffer, 0, n);
                }
            } catch (EOFException invalid) {
                throw new IOException("This file is too short to be a font.");
            }
            if (total < 32) throw new IOException("This file is too short to be a font.");
            StringBuilder idBuilder = new StringBuilder(64);
            for (byte b : digest.digest())
                idBuilder.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            String id = idBuilder.toString();
            File file = file(id);
            if (!file.isFile() && !partial.renameTo(file)) throw new IOException("Could not save the font.");
            JSONObject all = read();
            String label = name.replaceFirst("(?i)\\.(?:ttf|otf|woff2?)$", "");
            JSONObject record = new JSONObject().put("id", id).put("type", mime)
                .put("name", label.substring(0, Math.min(100, label.length())));
            all.put(id, record);
            FileOutputStream out = metadata.startWrite();
            try {
                out.write(all.toString().getBytes(StandardCharsets.UTF_8));
                metadata.finishWrite(out);
            } catch (Exception error) {
                metadata.failWrite(out);
                throw error;
            }
            return record;
        } finally {
            partial.delete();
        }
    }

    File file(String id) throws IOException {
        if (!id.matches("[a-f0-9]{64}")) throw new IOException("Invalid font ID.");
        return new File(directory, id);
    }

    synchronized String type(String id) throws Exception {
        JSONObject font = read().optJSONObject(id);
        if (font == null) throw new IOException("This font is not installed.");
        return font.getString("type");
    }

    private static String mime(byte[] signature) {
        if (signature[0] == 0 && signature[1] == 1 && signature[2] == 0 && signature[3] == 0) return "font/ttf";
        return switch (new String(signature, StandardCharsets.US_ASCII)) {
            case "OTTO" -> "font/otf";
            case "wOFF" -> "font/woff";
            case "wOF2" -> "font/woff2";
            default -> null;
        };
    }
}
