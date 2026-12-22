package local.cindercat.reader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONArray;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class WordNetTest {
    @Test public void packagedDictionaryFindsWordsAndInflections() throws Exception {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var dictionary = new WordNet(context);
        assertTrue(hasWord(dictionary.lookup("‘Aardvark!’"), "aardvark"));
        assertTrue(hasWord(dictionary.lookup("walked"), "walk"));
        assertTrue(hasWord(dictionary.lookup("went"), "go"));
        assertEquals(0, dictionary.lookup("florbnzz").length());
    }

    private static boolean hasWord(JSONArray entries, String word) throws Exception {
        for (int i = 0; i < entries.length(); i++) {
            var entry = entries.getJSONObject(i);
            if (word.equalsIgnoreCase(entry.getString("word")) && !entry.getString("definition").isEmpty()) return true;
        }
        return false;
    }
}
