package local.cindercat.reader;

import android.app.Activity;
import local.cindercat.reader.update.AutoUpdateJob;
import local.cindercat.reader.update.UpdateSettings;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.util.Base64;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import androidx.webkit.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String ORIGIN = "https://" + HOST;
    private static final int IMPORT = 110, EXPORT = 111, RESTORE = 112, PAIR_DEVICE = 113, IMPORT_FONT = 114;
    private final ExecutorService storage = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService loginWorker = Executors.newSingleThreadScheduledExecutor();
    private WebView web;
    private Library library;
    private WordNet wordNet;
    private SecretStore secrets;
    private DavSync dav;
    private ReaderFonts fonts;
    private JavaScriptReplyProxy pickerReply;
    private JavaScriptReplyProxy screen;
    private int pickerId;
    private String exportValue;
    private String pairingServer;
    private volatile long loginGeneration;
    private volatile boolean ttsReady;
    private TextToSpeech tts;
    private Uri incoming;
    private Object systemBack;
    private final int defineSelectionId = View.generateViewId();

    private final UpdateSettings updates = new UpdateSettings(this, () -> {});

    @Override protected void onStart() {
        super.onStart();
        AutoUpdateJob.foreground(true);
    }

    @Override protected void onPause() {
        updates.onPause();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        updates.onResume();
    }

    @Override protected void onStop() {
        AutoUpdateJob.foreground(false);
        super.onStop();
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        library = new Library(this);
        wordNet = new WordNet(this);
        secrets = new SecretStore(this);
        dav = new DavSync(this);
        fonts = new ReaderFonts(this);
        incoming = Intent.ACTION_VIEW.equals(getIntent().getAction()) ? getIntent().getData() : null;
        FrameLayout container = new FrameLayout(this) {
            @Override public ActionMode startActionModeForChild(View child, ActionMode.Callback callback, int type) {
                if (child == web && type == ActionMode.TYPE_FLOATING && callback instanceof ActionMode.Callback2 nativeSelection) {
                    callback = withDefinition(nativeSelection);
                }
                return super.startActionModeForChild(child, callback, type);
            }
        };
        container.setBackgroundColor(getColor(R.color.brand_ash));
        container.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });
        setContentView(container);
        if (android.os.Build.VERSION.SDK_INT >= 33) systemBack = BackApi33.register(this, this::handleBack);
        if (!webViewIsSupported()) {
            TextView message = new TextView(this);
            message.setText(getString(R.string.webview_required, getString(R.string.app_name)));
            message.setTextSize(19);
            message.setTextColor(getColor(R.color.brand_charcoal));
            message.setGravity(Gravity.CENTER);
            message.setPadding(32, 32, 32, 32);
            container.addView(message, new FrameLayout.LayoutParams(-1, -1));
            return;
        }
        web = new WebView(this);
        container.addView(web, new FrameLayout.LayoutParams(-1, -1));
        var loader = new WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/res/", new WebViewAssetLoader.ResourcesPathHandler(this))
            .build();
        web.setBackgroundColor(getColor(R.color.brand_ash));
        var settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setBlockNetworkLoads(true);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !HOST.equals(request.getUrl().getHost());
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (!"https".equals(uri.getScheme()) || !HOST.equals(uri.getHost())) return missing();
                var segments = uri.getPathSegments();
                if (segments.size() == 2 && "font".equals(segments.get(0))) {
                    try {
                        String id = segments.get(1);
                        return new WebResourceResponse(fonts.type(id), null, new FileInputStream(fonts.file(id)));
                    } catch (Exception ignored) { return missing(); }
                }
                if (segments.size() == 2 && ("book".equals(segments.get(0)) || "cover".equals(segments.get(0)))) {
                    try {
                        String id = segments.get(1);
                        boolean book = segments.get(0).equals("book");
                        File file = book ? library.bookFile(id) : library.coverFile(id);
                        WebResourceResponse response = new WebResourceResponse(book ? "application/octet-stream" : "image/jpeg", null, new FileInputStream(file));
                        response.setResponseHeaders(java.util.Map.of("Cache-Control", "no-store", "Content-Length", Long.toString(file.length())));
                        return response;
                    } catch (Exception ignored) { return missing(); }
                }
                var result = loader.shouldInterceptRequest(uri);
                if (result != null && uri.getPath() != null && uri.getPath().endsWith(".mjs")) result.setMimeType("application/javascript");
                if (result != null && uri.getPath() != null && uri.getPath().endsWith(".wasm")) result.setMimeType("application/wasm");
                return result == null ? missing() : result;
            }
        });
        WebViewCompat.addWebMessageListener(web, "ReaderHost", Set.of(ORIGIN), (view, message, source, main, reply) -> {
            if (!main || !ORIGIN.equals(source.toString())) return;
            try {
                String input = message.getData();
                if (input != null && input.length() < 750_000) handle(new JSONObject(input), reply);
            } catch (Exception error) { showError("The reader could not handle this action."); }
        });
        if (BuildConfigDebug.enabled(this)) WebView.setWebContentsDebuggingEnabled(true);
        web.loadUrl(ORIGIN + "/assets/index.html");
    }

    private ActionMode.Callback2 withDefinition(ActionMode.Callback2 selection) {
        return new ActionMode.Callback2() {
            private boolean addDefinition(Menu menu) {
                if (menu.size() == 0 || menu.findItem(defineSelectionId) != null) return false;
                menu.add(Menu.NONE, defineSelectionId, 1, R.string.define_word)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
                return true;
            }

            @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                boolean available = selection.onCreateActionMode(mode, menu);
                if (available) addDefinition(menu);
                return available;
            }

            @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                boolean changed = selection.onPrepareActionMode(mode, menu);
                return addDefinition(menu) || changed;
            }

            @Override public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                if (item.getItemId() != defineSelectionId) return selection.onActionItemClicked(mode, item);
                web.evaluateJavascript("window.defineSelectedWord?.()", result -> {
                    if ("true".equals(result)) mode.finish();
                    else showError(getString(R.string.select_word_to_define));
                });
                return true;
            }

            @Override public void onDestroyActionMode(ActionMode mode) { selection.onDestroyActionMode(mode); }

            @Override public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                selection.onGetContentRect(mode, view, outRect);
            }
        };
    }

    private boolean webViewIsSupported() {
        var provider = WebViewCompat.getCurrentWebViewPackage(this);
        if (provider == null || provider.versionName == null) return false;
        try {
            return Integer.parseInt(provider.versionName.split("\\.", 2)[0]) >= 133
                && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER);
        } catch (NumberFormatException version) { return false; }
    }

    private static WebResourceResponse missing() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", java.util.Map.of(),
            new ByteArrayInputStream(new byte[0]));
    }

    private void showError(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }

    private void handle(JSONObject msg, JavaScriptReplyProxy reply) throws Exception {
        int id = msg.getInt("id");
        String action = msg.getString("action");
        JSONObject data = msg.optJSONObject("data");
        if (data == null) data = new JSONObject();
        final JSONObject args = data;
        switch (action) {
            case "start" -> {
                screen = reply;
                work(storage, id, reply, () -> {
                    if (incoming != null) {
                        Uri item = incoming;
                        incoming = null;
                        try { return library.importBook(item).put("sync", secrets.summary()); }
                        catch (Exception e) { return new JSONObject().put("library", library.list()).put("sync", secrets.summary()).put("importError", e.getMessage()); }
                    }
                    return new JSONObject().put("library", library.list()).put("sync", secrets.summary());
                });
            }
            case "library" -> work(storage, id, reply, library::list);
            case "define" -> work(storage, id, reply, () -> wordNet.lookup(args.getString("term")));
            case "addReader" -> work(storage, id, reply, () -> {
                library.readers.addAndSelect(args.getString("name"));
                if (secrets.get() != null) SyncJob.pending(this);
                return library.list();
            });
            case "switchReader" -> work(storage, id, reply, () -> {
                library.readers.select(args.getString("reader"));
                return library.list();
            });
            case "fonts" -> work(storage, id, reply, fonts::list);
            case "importFont" -> openPicker(id, reply, IMPORT_FONT);
            case "record" -> work(storage, id, reply, () -> {
                library.put(args.optString("reader", ReaderProfiles.DEFAULT), args.getString("key"), args.getJSONObject("value"));
                if (secrets.get() != null) SyncJob.pending(this);
                return null;
            });
            case "cover" -> work(storage, id, reply, () -> {
                library.saveCover(args.getString("id"), Base64.decode(args.getString("jpeg"), Base64.DEFAULT));
                return null;
            });
            case "pick" -> openPicker(id, reply, IMPORT);
            case "restore" -> openPicker(id, reply, RESTORE);
            case "export" -> {
                if (pickerReply != null) { deliver(reply, id, null, "A file picker is already open."); return; }
                pickerReply = reply;
                pickerId = id;
                exportValue = args.optString("text");
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(args.optString("mime", "text/plain")).putExtra(Intent.EXTRA_TITLE, args.optString("name", "Reading notes.txt"));
                try { startActivityForResult(intent, EXPORT); } catch (Exception error) { pickerReply = null; deliver(reply, id, null, error.getMessage()); }
            }
            case "connection" -> work(storage, id, reply, secrets::summary);
            case "devicePairingRequest" -> work(storage, id, reply, DevicePairing::request);
            case "pairDevice" -> {
                if (pickerReply != null) { deliver(reply, id, null, "A file picker is already open."); return; }
                try {
                    pairingServer = DavSync.normalize(args.optString("server"));
                    openPicker(id, reply, PAIR_DEVICE);
                    if (pickerReply == null) pairingServer = null;
                } catch (IOException error) {
                    deliver(reply, id, null, error.getMessage());
                }
            }
            case "readerChrome" -> {
                if (args.optBoolean("keepAwake")) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                setReaderChrome(args.optBoolean("hidden"));
                deliver(reply, id, null, null);
            }
            case "appUpdates" -> {
                updates.open();
                deliver(reply, id, null, null);
            }
            case "openBrandWebsite" -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.app_website))));
                    deliver(reply, id, null, null);
                } catch (android.content.ActivityNotFoundException error) {
                    deliver(reply, id, null, "No browser is available to open cindercat.cc.");
                }
            }
            case "connect" -> work(network, id, reply, () -> {
                dav.connect(args.put("upload", false));
                SyncJob.periodic(this);
                return secrets.summary();
            });
            case "login" -> work(network, id, reply, () -> {
                String server = DavSync.normalize(args.getString("server"));
                JSONObject flow = DavSync.beginLogin(server);
                long generation = ++loginGeneration;
                runOnUiThread(() -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(flow.optString("login")))));
                schedulePoll(server, flow.getJSONObject("poll"), generation, 65);
                return null;
            });
            case "disconnect" -> work(network, id, reply, () -> {
                loginGeneration++;
                secrets.clear();
                secrets.status("Reading sync is off.");
                SyncJob.cancel(this);
                return secrets.summary();
            });
            case "bookUploads" -> work(network, id, reply, () -> {
                JSONObject config = secrets.get();
                if (config == null) throw new IOException("Connect Nextcloud first.");
                secrets.save(config.put("upload", args.optBoolean("enabled")));
                SyncJob.pending(this);
                return secrets.summary();
            });
            case "sync" -> work(network, id, reply, () -> {
                dav.sync();
                return new JSONObject().put("library", library.list()).put("sync", secrets.summary());
            });
            case "download" -> work(network, id, reply, () -> {
                dav.download(args.getString("id"));
                return library.list();
            });
            case "catalog" -> work(network, id, reply, () -> new BookCatalog(library).browse(args.getString("url")));
            case "catalogDownload" -> work(network, id, reply, () -> {
                JSONObject imported = new BookCatalog(library).download(args);
                if (secrets.get() != null) SyncJob.pending(this);
                return imported;
            });
            case "backupData" -> work(storage, id, reply, () -> library.backup(library.readers.active()));
            case "ttsStart" -> speak(args, id, reply);
            case "ttsStop" -> {
                if (tts != null) tts.stop();
                deliver(reply, id, null, null);
            }
            default -> deliver(reply, id, null, "Unsupported action.");
        }
    }

    private void schedulePoll(String server, JSONObject poll, long run, int attempts) {
        loginWorker.schedule(() -> {
            if (run != loginGeneration || isFinishing()) return;
            try {
                JSONObject config = DavSync.pollLogin(server, poll);
                if (config == null) {
                    if (attempts <= 1) throw new IOException("Nextcloud sign-in expired. Try again.");
                    schedulePoll(server, poll, run, attempts - 1);
                    return;
                }
                if (run != loginGeneration) return;
                dav.connect(config);
                SyncJob.periodic(this);
                notifyScreen("connectionChanged", secrets.summary());
            } catch (Exception error) {
                secrets.status(safeMessage(error));
                try { notifyScreen("connectionChanged", secrets.summary()); } catch (Exception ignored) {}
            }
        }, 4, TimeUnit.SECONDS);
    }

    private void notifyScreen(String event, JSONObject value) {
        runOnUiThread(() -> {
            if (screen == null) return;
            try { screen.postMessage(new JSONObject().put("event", event).put("value", value).toString()); }
            catch (Exception ignored) {}
        });
    }

    private void openPicker(int id, JavaScriptReplyProxy reply, int code) {
        if (pickerReply != null) { deliver(reply, id, null, "A file picker is already open."); return; }
        pickerReply = reply;
        pickerId = id;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        if (code == IMPORT) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try { startActivityForResult(intent, code); } catch (Exception error) { pickerReply = null; deliver(reply, id, null, error.getMessage()); }
    }

    @Override protected void onActivityResult(int code, int result, Intent intent) {
        super.onActivityResult(code, result, intent);
        JavaScriptReplyProxy reply = pickerReply;
        int id = pickerId;
        pickerReply = null;
        String expectedPairingServer = pairingServer;
        pairingServer = null;
        if (reply == null) return;
        if (result != RESULT_OK || intent == null) { deliver(reply, id, null, null); return; }
        if (code == IMPORT) {
            work(storage, id, reply, () -> {
                JSONArray imported = new JSONArray(), failures = new JSONArray();
                var list = intent.getClipData();
                int count = list == null ? 1 : list.getItemCount();
                for (int i = 0; i < count; i++) {
                    Uri uri = list == null ? intent.getData() : list.getItemAt(i).getUri();
                    if (uri == null) continue;
                    try { imported.put(library.importBook(uri).getString("id")); }
                    catch (Exception error) { failures.put(safeMessage(error)); }
                }
                if (secrets.get() != null) SyncJob.pending(this);
                return new JSONObject().put("ids", imported).put("failures", failures).put("library", library.list());
            });
        } else if (code == EXPORT && intent.getData() != null) {
            String value = exportValue;
            exportValue = null;
            work(storage, id, reply, () -> {
                try (OutputStream out = getContentResolver().openOutputStream(intent.getData(), "wt")) {
                    if (out == null) throw new IOException("Android could not open the destination.");
                    out.write(value.getBytes(StandardCharsets.UTF_8));
                }
                return new JSONObject().put("saved", true);
            });
        } else if (code == IMPORT_FONT && intent.getData() != null) {
            work(storage, id, reply, () -> fonts.importFont(intent.getData()));
        } else if (code == PAIR_DEVICE && intent.getData() != null) {
            work(network, id, reply, () -> {
                JSONObject envelope;
                try (InputStream in = getContentResolver().openInputStream(intent.getData())) {
                    if (in == null) throw new IOException("Android could not open the pairing file.");
                    byte[] bytes = new byte[4097];
                    int length = 0;
                    while (length < bytes.length) {
                        int read = in.read(bytes, length, bytes.length - length);
                        if (read == -1) break;
                        length += read;
                    }
                    if (length == bytes.length) throw new IOException("The pairing file is too large.");
                    try { envelope = new JSONObject(new String(bytes, 0, length, StandardCharsets.UTF_8)); }
                    catch (JSONException error) { throw new IOException("Choose a CinderLiber device pairing file."); }
                }
                if (expectedPairingServer == null) throw new IOException("Confirm your Nextcloud server and try again.");
                dav.connect(DevicePairing.open(envelope, expectedPairingServer));
                SyncJob.periodic(this);
                return secrets.summary();
            });
        } else if (code == RESTORE && intent.getData() != null) {
            work(storage, id, reply, () -> {
                try (InputStream in = getContentResolver().openInputStream(intent.getData())) {
                    if (in == null) throw new IOException("Android could not open the backup.");
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    for (int n; (n = in.read(buffer)) != -1;) {
                        if (out.size() + n > 8 * 1024 * 1024) throw new IOException("Backup is too large.");
                        out.write(buffer, 0, n);
                    }
                    JSONObject backup = new JSONObject(out.toString("UTF-8"));
                    if (backup.optInt("version") != 1) throw new IOException(getString(R.string.invalid_backup, getString(R.string.app_name)));
                    library.restore(library.readers.active(), backup.getJSONObject("records"));
                    if (secrets.get() != null) SyncJob.pending(this);
                    return library.list();
                }
            });
        } else deliver(reply, id, null, null);
    }

    private void setReaderChrome(boolean hidden) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller == null) return;
            if (hidden) {
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
            } else controller.show(WindowInsets.Type.systemBars());
        } else {
            getWindow().getDecorView().setSystemUiVisibility(hidden
                ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
    }

    private void speak(JSONObject args, int id, JavaScriptReplyProxy reply) {
        if (tts == null) {
            tts = new TextToSpeech(this, status -> runOnUiThread(() -> {
                ttsReady = status == TextToSpeech.SUCCESS;
                if (ttsReady) speak(args, id, reply);
                else deliver(reply, id, null, "Android could not start its text-to-speech engine.");
            }));
            return;
        }
        if (!ttsReady) { deliver(reply, id, null, "Text-to-speech is starting. Try again."); return; }
        String text = args.optString("text");
        if (text.isBlank()) { deliver(reply, id, null, "There is no selectable text on this page."); return; }
        try {
            var voices = tts.getVoices();
            var locale = java.util.Locale.forLanguageTag(args.optString("language", "en"));
            var voice = voices == null ? null : voices.stream()
                .filter(v -> !v.isNetworkConnectionRequired() && v.getLocale().getLanguage().equals(locale.getLanguage()))
                .findFirst().orElse(null);
            if (voice == null) { deliver(reply, id, null, "Install an offline Android voice for this language."); return; }
            int speed = args.optInt("speed", 100);
            tts.setVoice(voice);
            tts.setSpeechRate(Math.max(0.5f, Math.min(2, speed / 100f)));
            int max = Math.min(3000, TextToSpeech.getMaxSpeechInputLength());
            tts.stop();
            tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                @Override public void onStart(String value) {}
                @Override public void onError(String value) { notifyScreen("speechEnded", new JSONObject()); }
                @Override public void onDone(String value) { if (value.equals("last")) notifyScreen("speechEnded", new JSONObject()); }
            });
            for (int first = 0; first < text.length();) {
                int end = Math.min(text.length(), first + max);
                if (end < text.length()) {
                    int split = text.lastIndexOf(' ', end);
                    if (split > first) end = split;
                }
                tts.speak(text.substring(first, end), TextToSpeech.QUEUE_ADD, null, end == text.length() ? "last" : "speech-" + first);
                first = end;
            }
            deliver(reply, id, null, null);
        } catch (Exception e) { deliver(reply, id, null, "Android text-to-speech could not read this passage."); }
    }

    private interface Task { Object run() throws Exception; }

    private void work(ExecutorService executor, int id, JavaScriptReplyProxy reply, Task task) {
        executor.submit(() -> {
            try { deliver(reply, id, task.run(), null); }
            catch (Exception error) { deliver(reply, id, null, safeMessage(error)); }
        });
    }

    private static String safeMessage(Exception error) {
        return error instanceof IOException && error.getMessage() != null ? error.getMessage() : "The reader could not finish this action.";
    }

    private void deliver(JavaScriptReplyProxy reply, int id, Object value, String error) {
        runOnUiThread(() -> {
            try {
                JSONObject response = new JSONObject().put("id", id);
                if (error == null) response.put("value", value == null ? JSONObject.NULL : value);
                else response.put("error", error);
                reply.postMessage(response.toString());
            } catch (Exception ignored) {}
        });
    }

    @SuppressLint("GestureBackNavigation") // API 26 through 32 dispatch Back through this callback.
    @Override public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (web == null) { leaveReader(); return; }
        web.evaluateJavascript("window.goBackInReader?.()", handled -> {
            if ("false".equals(handled) && !isFinishing() && !isDestroyed()) leaveReader();
        });
    }

    private void leaveReader() {
        if (!(isTaskRoot() && Intent.ACTION_MAIN.equals(getIntent().getAction()) && moveTaskToBack(false))) finish();
    }

    @Override protected void onDestroy() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && systemBack != null) BackApi33.unregister(this, systemBack);
        loginGeneration++;
        loginWorker.shutdownNow();
        storage.shutdown();
        network.shutdown();
        if (tts != null) tts.shutdown();
        if (web != null) web.destroy();
        super.onDestroy();
    }

    private static final class BuildConfigDebug {
        static boolean enabled(Activity a) {
            return (a.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        }
    }

    @androidx.annotation.RequiresApi(33)
    private static final class BackApi33 {
        static Object register(Activity activity, Runnable handler) {
            OnBackInvokedCallback callback = handler::run;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            return callback;
        }

        static void unregister(Activity activity, Object callback) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) callback);
        }
    }
}
