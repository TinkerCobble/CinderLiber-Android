package local.cindercat.reader;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.util.AtomicFile;
import java.io.File;
import java.io.IOException;
import java.text.Normalizer;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

final class WordNet {
    private static final String DATABASE = "wordnet-2026.db";
    private static final Object EXTRACT_LOCK = new Object();
    private static final String[][] INFLECTIONS = {
        {"ies", "y", "nv"}, {"ves", "f", "n"}, {"ves", "fe", "n"},
        {"ches", "ch", "n"}, {"shes", "sh", "n"}, {"xes", "x", "n"}, {"zes", "z", "n"},
        {"ses", "s", "n"}, {"men", "man", "n"}, {"s", "", "nv"},
        {"es", "e", "v"}, {"es", "", "v"}, {"ed", "e", "v"}, {"ed", "", "v"},
        {"ing", "e", "v"}, {"ing", "", "v"}, {"er", "", "as"}, {"est", "", "as"},
        {"er", "e", "as"}, {"est", "e", "as"}
    };

    private final Context context;

    WordNet(Context context) {
        this.context = context.getApplicationContext();
    }

    JSONArray lookup(String selected) throws Exception {
        String word = Normalizer.normalize(selected, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replace('’', '\'').replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "")
            .replaceAll("[\\p{Z}\\s]+", " ");
        if (word.isEmpty() || word.length() > 96) return new JSONArray();
        try (var database = SQLiteDatabase.openDatabase(databaseFile().getPath(), null, SQLiteDatabase.OPEN_READONLY)) {
            var exact = definitions(database, word, "nvasr");
            if (exact.length() > 0 || word.indexOf(' ') >= 0) return exact;
            for (var rule : INFLECTIONS) {
                String suffix = rule[0];
                if (word.length() <= suffix.length() + 1 || !word.endsWith(suffix)) continue;
                String stem = word.substring(0, word.length() - suffix.length()) + rule[1];
                var result = definitions(database, stem, rule[2]);
                if (result.length() > 0) return result;
                if (rule[1].isEmpty() && stem.length() > 2 && stem.charAt(stem.length() - 1) == stem.charAt(stem.length() - 2)) {
                    result = definitions(database, stem.substring(0, stem.length() - 1), rule[2]);
                    if (result.length() > 0) return result;
                }
            }
            return exact;
        }
    }

    private static JSONArray definitions(SQLiteDatabase db, String term, String parts) throws Exception {
        var result = new JSONArray();
        try (var rows = db.rawQuery("""
            SELECT entry.lemma, entry.pos, gloss.definition
            FROM term JOIN entry ON term.entry_id = entry.id
            JOIN sense ON sense.entry_id = entry.id JOIN gloss ON sense.gloss_id = gloss.id
            WHERE term.form = ? AND instr(?, entry.pos) > 0
            ORDER BY term.priority, sense.rank, entry.id LIMIT 12
            """, new String[]{term, parts})) {
            while (rows.moveToNext()) {
                String part = switch (rows.getString(1)) {
                    case "n" -> "noun";
                    case "v" -> "verb";
                    case "a", "s" -> "adjective";
                    case "r" -> "adverb";
                    default -> "";
                };
                result.put(new JSONObject().put("word", rows.getString(0)).put("part", part)
                    .put("definition", rows.getString(2)));
            }
        }
        return result;
    }

    private File databaseFile() throws IOException {
        File file = new File(context.getNoBackupFilesDir(), DATABASE);
        synchronized (EXTRACT_LOCK) {
            if (file.isFile()) return file;
            var destination = new AtomicFile(file);
            try (var asset = context.getAssets().open(DATABASE)) {
                var out = destination.startWrite();
                try {
                    byte[] buffer = new byte[32_768];
                    for (int count; (count = asset.read(buffer)) != -1;) out.write(buffer, 0, count);
                    destination.finishWrite(out);
                } catch (IOException e) {
                    destination.failWrite(out);
                    throw e;
                }
            }
            return file;
        }
    }
}
