package com.discforge.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int PICK_AUDIO = 42, PICK_COVER = 43;
    private static final int INK = 0xff171d30, CARD = 0xff212941, WELL = 0xff121727, LINE = 0xff36405f,
            TEXT = 0xffeef1fa, MUTE = 0xff9ea9c8, EMBER = 0xffffb454, GOOD = 0xff6fdcb0, BAD = 0xffff8c8c;

    private static final class Track {
        Uri uri;
        String filename, title, artist;
        double seconds;
        long size;
    }

    private interface Job {
        void run() throws Exception;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Track> tracks = new ArrayList<>();
    private Uri cover;
    private boolean uploading, polling, visible;
    private volatile String pcAddress = "", pcToken = "";  // as last entered on the PC tab

    private final LinearLayout[] pages = new LinearLayout[3];
    private final Button[] tabs = new Button[3];
    private ScrollView scroll;
    private EditText host, token, album, artist, year, genre;
    private TextView connection, message, total, barText;
    private LinearLayout trackBox, libraryBox, bar;
    private ProgressBar barProgress, uploadProgress;
    private Button barButton, uploadButton, ejectButton;
    private ImageView coverView;
    private DiscView disc;
    private JSONArray drives = new JSONArray();

    // ------------------------------------------------------------ screen
    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = column(null);
        root.setBackgroundColor(INK);
        root.setFitsSystemWindows(true);
        setContentView(root);

        LinearLayout head = column(root);
        head.setPadding(dp(16), dp(12), dp(16), dp(4));
        label(head, "DiscForge", 24, TEXT).setTypeface(Typeface.DEFAULT_BOLD);
        connection = label(head, "Not connected", 14, MUTE);
        LinearLayout tabRow = row(head);
        String[] names = {"New album", "Saved", "PC"};
        for (int i = 0; i < 3; i++) {
            final int n = i;
            tabs[i] = button(tabRow, names[i], new Runnable() { public void run() { show(n); } });
            tabs[i].setLayoutParams(weighted());
        }

        bar = column(root);
        bar.setBackground(shape(CARD, EMBER));
        bar.setPadding(dp(16), dp(10), dp(16), dp(10));
        barText = label(bar, "", 15, TEXT);
        barProgress = progress(bar);
        barButton = button(bar, "Cancel", null);
        bar.setVisibility(View.GONE);

        message = label(root, "", 14, TEXT);
        message.setPadding(dp(16), dp(8), dp(16), dp(8));
        message.setVisibility(View.GONE);

        scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout body = column(null);
        body.setPadding(dp(16), dp(8), dp(16), dp(32));
        scroll.addView(body);
        for (int i = 0; i < 3; i++) pages[i] = column(body);
        buildNewPage(pages[0]);
        libraryBox = column(pages[1]);
        buildPcPage(pages[2]);

        restore();
        if (host.getText().length() > 0 && token.getText().length() > 0) {
            show(0);
            connect();
        } else {
            show(2);
        }
    }

    private void buildNewPage(LinearLayout page) {
        disc = new DiscView(this);
        page.addView(disc, new LinearLayout.LayoutParams(-1, dp(200)));
        total = label(page, "", 20, TEXT);
        total.setGravity(Gravity.CENTER);
        album = field(page, "Album title");
        artist = field(page, "Album artist");
        LinearLayout extra = row(page);
        year = field(extra, "Year");
        year.setInputType(InputType.TYPE_CLASS_NUMBER);
        year.setLayoutParams(new LinearLayout.LayoutParams(dp(100), -2));
        genre = field(extra, "Genre");
        genre.setLayoutParams(weighted());

        LinearLayout coverRow = row(page);
        coverView = new ImageView(this);
        coverView.setBackground(shape(WELL, LINE));
        coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        coverView.setContentDescription("Cover art");
        coverRow.addView(coverView, new LinearLayout.LayoutParams(dp(64), dp(64)));
        button(coverRow, "Choose cover art", new Runnable() {
            public void run() { pick("image/*", false, PICK_COVER); }
        }).setLayoutParams(weighted());

        button(page, "Add audio tracks", new Runnable() {
            public void run() { pick("audio/*", true, PICK_AUDIO); }
        });
        trackBox = column(page);
        uploadButton = button(page, "Save album to DiscForge", new Runnable() { public void run() { upload(); } });
        primary(uploadButton);
        uploadProgress = progress(page);
        uploadProgress.setVisibility(View.GONE);
        button(page, "Clear form", new Runnable() {
            public void run() {
                confirm("Clear the tracks and details?", "Clear", new Runnable() { public void run() { clearForm(); } });
            }
        });
    }

    private void buildPcPage(LinearLayout page) {
        label(page, "On the DiscForge PC, run discforge-pairing to see its address and token.", 15, MUTE);
        host = field(page, "PC address, like 192.168.1.50");
        host.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        token = field(page, "Pairing token");
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        primary(button(page, "Connect", new Runnable() { public void run() { connect(); } }));
        ejectButton = button(page, "Eject disc tray", new Runnable() {
            public void run() {
                background(new Job() {
                    public void run() throws Exception {
                        api().post("/api/eject", new JSONObject());
                        say("Tray opened.", false);
                    }
                });
            }
        });
        ejectButton.setEnabled(false);
    }

    private void show(int page) {
        for (int i = 0; i < 3; i++) {
            pages[i].setVisibility(i == page ? View.VISIBLE : View.GONE);
            tabs[i].setTextColor(i == page ? EMBER : MUTE);
        }
        message.setVisibility(View.GONE);
        scroll.scrollTo(0, 0);
        if (page == 1) loadLibrary();
    }

    // ------------------------------------------------------------ connecting
    private Api api() throws IOException {
        return new Api(pcAddress, pcToken);
    }

    private void connect() {
        connection.setText("Connecting…");
        connection.setTextColor(MUTE);
        pcAddress = host.getText().toString();
        pcToken = token.getText().toString();
        save();
        background(new Job() {
            public void run() throws Exception {
                final JSONObject info;
                try {
                    info = api().get("/api/info");
                } catch (final Exception e) {
                    main.post(new Runnable() { public void run() { connection.setText("Not connected"); } });
                    throw e;
                }
                main.post(new Runnable() { public void run() { connected(info); } });
            }
        });
    }

    private void connected(JSONObject info) {
        drives = info.optJSONArray("drives");
        if (drives == null) drives = new JSONArray();
        JSONObject drive = drives.optJSONObject(0);
        JSONObject d = drive == null ? null : drive.optJSONObject("disc");
        String state = d == null ? "No CD writer found" : d.optString("message");
        connection.setText(info.optString("hostname") + ": " + state);
        connection.setTextColor(d != null && d.optString("state").equals("blank") ? GOOD : EMBER);
        ejectButton.setEnabled(drive != null);
        say("Connected.", false);
        JSONObject burn = info.optJSONObject("burn");
        if (burn != null && active(burn)) {
            showBurn(burn);
            startPolling();
        }
    }

    // ------------------------------------------------------------ picking files
    private void pick(String type, boolean many, int request) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(type);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many);
        startActivityForResult(i, request);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        final List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        for (Uri u : uris) {
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // Some file providers only grant access for this session, which is enough to upload.
            }
        }
        if (request == PICK_COVER && !uris.isEmpty()) {
            cover = uris.get(0);
            showCover();
        } else if (request == PICK_AUDIO) {
            background(new Job() {
                public void run() {
                    final List<Track> found = new ArrayList<>();
                    for (Uri u : uris) found.add(describe(u));
                    main.post(new Runnable() {
                        public void run() {
                            for (Track t : found) {
                                if (tracks.size() >= 99) {
                                    say("An audio CD holds at most 99 tracks.", true);
                                    break;
                                }
                                tracks.add(t);
                            }
                            renderTracks();
                            save();
                        }
                    });
                }
            });
        }
    }

    private Track describe(Uri u) {
        Track t = new Track();
        t.uri = u;
        t.filename = "track";
        t.artist = "";
        ContentResolver cr = getContentResolver();
        try (Cursor c = cr.query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int name = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), size = c.getColumnIndex(OpenableColumns.SIZE);
                if (name >= 0 && c.getString(name) != null) t.filename = c.getString(name);
                if (size >= 0) t.size = c.getLong(size);
            }
        }
        int dot = t.filename.lastIndexOf('.');
        t.title = dot > 0 ? t.filename.substring(0, dot) : t.filename;
        if (dot < 0) {  // the PC checks the extension
            String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(cr.getType(u));
            if (ext != null) t.filename += "." + ext;
        }
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        try {
            m.setDataSource(this, u);
            String ms = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (ms != null) t.seconds = Long.parseLong(ms) / 1000.0;
        } catch (RuntimeException ignored) {
            // The length is only for the meter; the PC measures it again.
        } finally {
            try {
                m.release();
            } catch (Exception ignored) {
                // nothing to do
            }
        }
        return t;
    }

    private void showCover() {
        coverView.setImageBitmap(cover == null ? null : decode(cover, 200));
    }

    private Bitmap decode(Uri uri, int target) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, o);
            }
            o.inSampleSize = 1;
            while (Math.max(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= target) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                return BitmapFactory.decodeStream(in, null, o);
            }
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    // ------------------------------------------------------------ track list
    private void renderTracks() {
        trackBox.removeAllViews();
        for (int i = 0; i < tracks.size(); i++) {
            final int n = i;
            final Track t = tracks.get(i);
            LinearLayout card = column(trackBox);
            card.setBackground(shape(CARD, LINE));
            card.setPadding(dp(10), dp(6), dp(10), dp(6));
            ((LinearLayout.LayoutParams) card.getLayoutParams()).topMargin = dp(8);
            label(card, "Track " + (i + 1) + (t.seconds > 0 ? ", " + clock(t.seconds) : ""), 13, MUTE);
            EditText title = field(card, "Title");
            title.setText(t.title);
            title.addTextChangedListener(new Watch() { void changed(String s) { t.title = s; } });
            EditText by = field(card, "Artist (blank uses album artist)");
            by.setText(t.artist);
            by.addTextChangedListener(new Watch() { void changed(String s) { t.artist = s; } });
            LinearLayout tools = row(card);
            Button up = button(tools, "Up", new Runnable() { public void run() { move(n, n - 1); } });
            up.setEnabled(i > 0);
            up.setLayoutParams(weighted());
            Button down = button(tools, "Down", new Runnable() { public void run() { move(n, n + 1); } });
            down.setEnabled(i < tracks.size() - 1);
            down.setLayoutParams(weighted());
            Button remove = button(tools, "Remove", new Runnable() {
                public void run() {
                    tracks.remove(n);
                    renderTracks();
                    save();
                }
            });
            remove.setTextColor(BAD);
            remove.setLayoutParams(weighted());
        }
        double[] lengths = new double[tracks.size()];
        double sum = 0;
        for (int i = 0; i < lengths.length; i++) {
            lengths[i] = tracks.get(i).seconds;
            sum += Math.max(lengths[i], 4);
        }
        disc.setTracks(lengths);
        boolean over = sum > DiscView.CAPACITY;
        total.setText(over ? clock(sum - DiscView.CAPACITY) + " too long for an 80 minute disc"
                : clock(sum) + " used, " + clock(DiscView.CAPACITY - sum) + " free");
        total.setTextColor(over ? BAD : TEXT);
    }

    private void move(int from, int to) {
        tracks.add(to, tracks.remove(from));
        renderTracks();
        save();
    }

    private void clearForm() {
        for (Track t : tracks) release(t.uri);
        if (cover != null) release(cover);
        tracks.clear();
        cover = null;
        album.setText("");
        artist.setText("");
        year.setText("");
        genre.setText("");
        showCover();
        renderTracks();
        save();
    }

    private void release(Uri u) {
        try {
            getContentResolver().releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // permission was never persisted
        }
    }

    // ------------------------------------------------------------ upload
    private void upload() {
        if (uploading) return;
        if (album.getText().toString().trim().isEmpty() || artist.getText().toString().trim().isEmpty()) {
            say("Enter the album title and artist first.", true);
            return;
        }
        if (tracks.isEmpty()) {
            say("Add at least one audio track.", true);
            return;
        }
        final Map<String, String> fields = new LinkedHashMap<>();
        fields.put("album", album.getText().toString());
        fields.put("artist", artist.getText().toString());
        fields.put("year", year.getText().toString());
        fields.put("genre", genre.getText().toString());
        final List<Api.Part> parts = new ArrayList<>();
        long size = 0;
        int n = 0;
        for (final Track t : tracks) {
            n++;
            fields.put("title_" + n, t.title);
            fields.put("artist_" + n, t.artist);
            size += t.size;
            parts.add(new Api.Part("tracks", t.filename, new Api.Source() {
                public InputStream open() throws IOException {
                    return getContentResolver().openInputStream(t.uri);
                }
            }));
        }
        final Uri art = cover;
        if (art != null) {
            // Re-encoded as JPEG, so HEIC photos and huge images work too.
            parts.add(new Api.Part("cover", "cover.jpg", new Api.Source() {
                public InputStream open() throws IOException {
                    Bitmap b = decode(art, 1200);
                    if (b == null) throw new IOException("Could not read the cover image. Choose another.");
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    b.compress(Bitmap.CompressFormat.JPEG, 90, out);
                    return new ByteArrayInputStream(out.toByteArray());
                }
            }));
        }
        final long expected = size;
        uploading = true;
        uploadButton.setEnabled(false);
        uploadProgress.setIndeterminate(expected <= 0);
        uploadProgress.setVisibility(View.VISIBLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        background(new Job() {
            public void run() throws Exception {
                try {
                    api().upload(fields, parts, new Api.Progress() {
                        int last;

                        public void sent(long bytes) {
                            final int percent = expected > 0 ? (int) Math.min(100, bytes * 100 / expected) : 0;
                            if (percent == last) return;
                            last = percent;
                            main.post(new Runnable() { public void run() { uploadProgress.setProgress(percent); } });
                        }
                    });
                    main.post(new Runnable() {
                        public void run() {
                            clearForm();
                            show(1);
                            say("Saved. Choose Burn when your blank disc is in.", false);
                        }
                    });
                } finally {
                    main.post(new Runnable() {
                        public void run() {
                            uploading = false;
                            uploadButton.setEnabled(true);
                            uploadProgress.setVisibility(View.GONE);
                            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        }
                    });
                }
            }
        });
    }

    // ------------------------------------------------------------ saved albums
    private void loadLibrary() {
        libraryBox.removeAllViews();
        if (pcAddress.isEmpty() || pcToken.isEmpty()) {
            label(libraryBox, "Connect to your PC to see saved albums.", 15, MUTE);
            return;
        }
        label(libraryBox, "Loading…", 15, MUTE);
        background(new Job() {
            public void run() throws Exception {
                final JSONArray jobs = api().get("/api/jobs").getJSONArray("jobs");
                main.post(new Runnable() { public void run() { renderLibrary(jobs); } });
            }
        });
    }

    private void renderLibrary(JSONArray jobs) {
        libraryBox.removeAllViews();
        button(libraryBox, "Refresh", new Runnable() { public void run() { loadLibrary(); } });
        if (jobs.length() == 0) label(libraryBox, "No saved albums yet. Add tracks under New album.", 15, MUTE);
        for (int i = 0; i < jobs.length(); i++) {
            final JSONObject job = jobs.optJSONObject(i);
            if (job == null) continue;
            final String id = job.optString("id"), name = job.optString("album"), status = job.optString("status");
            LinearLayout card = column(libraryBox);
            card.setBackground(shape(CARD, LINE));
            card.setPadding(dp(14), dp(10), dp(14), dp(10));
            ((LinearLayout.LayoutParams) card.getLayoutParams()).topMargin = dp(10);
            label(card, name, 18, TEXT).setTypeface(Typeface.DEFAULT_BOLD);
            label(card, job.optString("artist"), 15, TEXT);
            JSONArray t = job.optJSONArray("tracks");
            int count = t == null ? 0 : t.length();
            label(card, count + (count == 1 ? " track, " : " tracks, ") + clock(job.optDouble("seconds", 0)), 13, MUTE);
            label(card, statusText(status), 13, status.equals("burned") || status.equals("tested") ? GOOD
                    : status.contains("failed") || status.equals("interrupted") ? BAD : MUTE);
            LinearLayout actions = row(card);
            Button burn = button(actions, "Burn", new Runnable() { public void run() { askBurn(id, name); } });
            primary(burn);
            burn.setLayoutParams(weighted());
            final String log = job.optString("burn_log");
            if (!log.isEmpty()) {
                button(actions, "Log", new Runnable() {
                    public void run() {
                        new AlertDialog.Builder(MainActivity.this).setTitle("Burn log").setMessage(log)
                                .setPositiveButton("Close", null).show();
                    }
                }).setLayoutParams(weighted());
            }
            Button delete = button(actions, "Delete", new Runnable() {
                public void run() {
                    confirm("Delete \"" + name + "\" from the PC?", "Delete", new Runnable() {
                        public void run() {
                            background(new Job() {
                                public void run() throws Exception {
                                    api().delete("/api/jobs/" + id);
                                    main.post(new Runnable() { public void run() { loadLibrary(); } });
                                }
                            });
                        }
                    });
                }
            });
            delete.setTextColor(BAD);
            delete.setLayoutParams(weighted());
        }
    }

    private static String statusText(String status) {
        switch (status) {
            case "uploaded": return "Ready to burn";
            case "converting": return "Preparing";
            case "burning": return "Burning";
            case "burned": return "Burned";
            case "tested": return "Test passed";
            case "burn_failed": return "Burn failed";
            case "conversion_failed": return "Could not convert";
            case "interrupted": return "Interrupted";
            default: return status;
        }
    }

    // ------------------------------------------------------------ burning
    private void askBurn(final String id, String name) {
        final int[] speeds = {4, 8, 16, 24};
        final int[] chosen = {1};
        new AlertDialog.Builder(this)
                .setTitle("Burn \"" + name + "\"?")
                .setSingleChoiceItems(new String[]{"4× speed", "8× speed (recommended)", "16× speed", "24× speed"}, 1,
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) { chosen[0] = which; }
                        })
                .setNeutralButton("Test run", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) { burn(id, speeds[chosen[0]], true); }
                })
                .setNegativeButton("Not now", null)
                .setPositiveButton("Burn disc", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) { burn(id, speeds[chosen[0]], false); }
                })
                .show();
    }

    private void burn(final String id, final int speed, final boolean simulate) {
        background(new Job() {
            public void run() throws Exception {
                JSONObject body = new JSONObject();
                body.put("confirm", "BURN AUDIO CD").put("speed", speed).put("simulate", simulate);
                final JSONObject state = api().post("/api/burn/" + id, body).getJSONObject("burn");
                main.post(new Runnable() {
                    public void run() {
                        showBurn(state);
                        startPolling();
                    }
                });
            }
        });
    }

    private static boolean active(JSONObject burn) {
        String s = burn.optString("state");
        return s.equals("preparing") || s.equals("converting") || s.equals("writing");
    }

    private void showBurn(final JSONObject burn) {
        final boolean running = active(burn);
        bar.setVisibility(View.VISIBLE);
        String state = burn.optString("state");
        barText.setText(burn.optString("album") + "\n" + burn.optString("message"));
        barText.setTextColor(state.equals("failed") ? BAD : state.equals("done") ? GOOD : TEXT);
        barProgress.setProgress(burn.optInt("percent"));
        barProgress.setVisibility(running ? View.VISIBLE : View.GONE);
        // A real write cannot be cancelled without ruining the disc.
        boolean cancellable = running && !(state.equals("writing") && !burn.optBoolean("simulate"));
        barButton.setVisibility(cancellable || !running ? View.VISIBLE : View.GONE);
        barButton.setText(running ? "Cancel" : "Dismiss");
        barButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (!running) {
                    bar.setVisibility(View.GONE);
                    return;
                }
                background(new Job() {
                    public void run() throws Exception {
                        api().post("/api/burn/cancel", new JSONObject());
                    }
                });
            }
        });
    }

    private final Runnable poll = new Runnable() {
        public void run() {
            background(new Job() {
                public void run() {
                    JSONObject state = null;
                    try {
                        state = api().get("/api/burn").getJSONObject("burn");
                    } catch (IOException | JSONException e) {
                        say("Lost contact with the PC; retrying. " + e.getMessage(), true);
                    }
                    final JSONObject burn = state;
                    main.post(new Runnable() {
                        public void run() {
                            if (burn != null) showBurn(burn);
                            if (burn == null || active(burn)) {
                                if (visible) main.postDelayed(poll, 1500);
                                else polling = false;
                            } else {
                                polling = false;
                                if (pages[1].getVisibility() == View.VISIBLE) loadLibrary();
                            }
                        }
                    });
                }
            });
        }
    };

    private void startPolling() {
        if (polling) return;
        polling = true;
        main.postDelayed(poll, 800);
    }

    // ------------------------------------------------------------ saving state
    private void save() {
        JSONArray list = new JSONArray();
        try {
            for (Track t : tracks) {
                list.put(new JSONObject().put("uri", t.uri.toString()).put("filename", t.filename)
                        .put("title", t.title).put("artist", t.artist).put("seconds", t.seconds).put("size", t.size));
            }
        } catch (JSONException e) {
            return;
        }
        getPreferences(0).edit()
                .putString("host", host.getText().toString()).putString("token", token.getText().toString())
                .putString("album", album.getText().toString()).putString("artist", artist.getText().toString())
                .putString("year", year.getText().toString()).putString("genre", genre.getText().toString())
                .putString("cover", cover == null ? "" : cover.toString())
                .putString("tracks", list.toString()).apply();
    }

    private void restore() {
        SharedPreferences p = getPreferences(0);
        host.setText(p.getString("host", ""));
        token.setText(p.getString("token", ""));
        pcAddress = p.getString("host", "");
        pcToken = p.getString("token", "");
        album.setText(p.getString("album", ""));
        artist.setText(p.getString("artist", ""));
        year.setText(p.getString("year", ""));
        genre.setText(p.getString("genre", ""));
        try {
            JSONArray list = new JSONArray(p.getString("tracks", "[]"));
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                Track t = new Track();
                t.uri = Uri.parse(o.getString("uri"));
                t.filename = o.getString("filename");
                t.title = o.getString("title");
                t.artist = o.getString("artist");
                t.seconds = o.getDouble("seconds");
                t.size = o.getLong("size");
                tracks.add(t);
            }
        } catch (JSONException ignored) {
            tracks.clear();
        }
        String c = p.getString("cover", "");
        cover = c.isEmpty() ? null : Uri.parse(c);
        showCover();
        renderTracks();
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        if (bar.getVisibility() == View.VISIBLE && barProgress.getVisibility() == View.VISIBLE) startPolling();
    }

    @Override
    protected void onPause() {
        visible = false;
        save();
        super.onPause();
    }

    // ------------------------------------------------------------ helpers
    private void background(final Job job) {
        new Thread(new Runnable() {
            public void run() {
                try {
                    job.run();
                } catch (Exception e) {
                    say(e.getMessage() == null ? e.toString() : e.getMessage(), true);
                }
            }
        }).start();
    }

    private void say(final String text, final boolean error) {
        main.post(new Runnable() {
            public void run() {
                message.setText(text);
                message.setTextColor(error ? BAD : GOOD);
                message.setVisibility(View.VISIBLE);
            }
        });
    }

    private void confirm(String question, String yes, final Runnable action) {
        new AlertDialog.Builder(this).setMessage(question).setNegativeButton("Cancel", null)
                .setPositiveButton(yes, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) { action.run(); }
                }).show();
    }

    private static String clock(double seconds) {
        long s = Math.round(seconds);
        return s / 60 + ":" + (s % 60 < 10 ? "0" : "") + s % 60;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable shape(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setStroke(dp(1), stroke);
        g.setCornerRadius(dp(10));
        return g;
    }

    private LinearLayout column(ViewGroup parent) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        if (parent != null) parent.addView(l, new LinearLayout.LayoutParams(-1, -2));
        return l;
    }

    private LinearLayout row(ViewGroup parent) {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(l, new LinearLayout.LayoutParams(-1, -2));
        return l;
    }

    private LinearLayout.LayoutParams weighted() {
        return new LinearLayout.LayoutParams(0, -2, 1);
    }

    private TextView label(ViewGroup parent, String text, int size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setPadding(0, dp(3), 0, dp(3));
        parent.addView(t);
        return t;
    }

    private EditText field(ViewGroup parent, String hint) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setContentDescription(hint);
        e.setTextColor(TEXT);
        e.setTextSize(16);
        e.setHintTextColor(0xff7a86a8);
        e.setBackgroundTintList(ColorStateList.valueOf(LINE));
        parent.addView(e, new LinearLayout.LayoutParams(-1, -2));
        return e;
    }

    private Button button(ViewGroup parent, String text, final Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(TEXT);
        b.setBackgroundTintList(ColorStateList.valueOf(0xff333e61));
        if (action != null) {
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { action.run(); }
            });
        }
        parent.addView(b);
        return b;
    }

    private void primary(Button b) {
        b.setBackgroundTintList(ColorStateList.valueOf(EMBER));
        b.setTextColor(0xff241600);
        b.setTypeface(Typeface.DEFAULT_BOLD);
    }

    private ProgressBar progress(ViewGroup parent) {
        ProgressBar p = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        p.setMax(100);
        p.setProgressTintList(ColorStateList.valueOf(EMBER));
        p.setIndeterminateTintList(ColorStateList.valueOf(EMBER));
        parent.addView(p, new LinearLayout.LayoutParams(-1, -2));
        return p;
    }

    private abstract static class Watch implements TextWatcher {
        abstract void changed(String s);

        public void beforeTextChanged(CharSequence s, int a, int b, int c) { }

        public void onTextChanged(CharSequence s, int a, int b, int c) { }

        public void afterTextChanged(Editable e) { changed(e.toString()); }
    }
}
