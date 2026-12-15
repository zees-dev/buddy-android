package app.buddy.assistant;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlSerializer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Backup and move (Settings): chats, pictures and appearance settings. Linux state stays private: projects and
 * agent databases can contain credentials alongside ordinary files.
 */
final class Backup {
    private static final String[] PREFS = {"buddy", "buddy_sessions"};
    /** Allowlisted appearance, bubble and voice settings (key -> XML preference type). */
    private static final Map<String, String> SETTINGS = settingsAllowlist();

    private static Map<String, String> settingsAllowlist() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("bx", "int");
        m.put("by", "int");
        m.put("bubble", "boolean");
        m.put("tap_action", "string");
        m.put("panel_size", "string");
        m.put("face", "string");
        m.put("theme_mode", "string");
        m.put("accent", "int");
        m.put("surface", "string");
        m.put("term_font", "float");
        m.put("term_awake", "boolean");
        m.put("voice_engine", "string");
        m.put("voice_langs", "string");
        m.put("voice_lang", "string");
        m.put("speech_engine", "string");
        m.put("speech_voice", "string");
        return Collections.unmodifiableMap(m);
    }

    private Backup() {
    }

    /** Backups and restores under way (the Storage page clears nothing meanwhile): a count, as two can overlap. */
    private static final AtomicInteger runs = new AtomicInteger();

    static boolean running() {
        return runs.get() > 0;
    }

    /** Writes the backup to Downloads/Buddy and returns its name. */
    static String create(Context c) throws Exception {
        runs.incrementAndGet();
        try {
            return make(c);
        } finally {
            runs.decrementAndGet();
        }
    }

    private static String make(Context c) throws Exception {
        String name = "buddy-backup-" + new SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.ROOT).format(new Date()) + ".zip";
        File tmp = new File(c.getCacheDir(), "backup.zip");
        File prefsDir = new File(c.getApplicationInfo().dataDir, "shared_prefs");
        try {
            try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(tmp))) {
                z.putNextEntry(new ZipEntry("buddy-backup.txt"));
                z.write(("Buddy " + BuildInfo.VERSION + " backup\n").getBytes(StandardCharsets.UTF_8));
                for (String p : PREFS) {
                    File f = new File(prefsDir, p + ".xml");
                    if (!f.isFile()) continue;
                    String xml = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                    xml = settingsXml(xml, p);
                    z.putNextEntry(new ZipEntry("prefs/" + p + ".xml"));
                    z.write(xml.getBytes(StandardCharsets.UTF_8));
                }
                addTree(z, new File(c.getFilesDir(), "chats"), "files/chats/");
                addTree(z, new File(c.getFilesDir(), "attachments"), "files/attachments/");
                File face = new File(c.getFilesDir(), "face.png");
                if (face.isFile()) addFile(z, face, "files/face.png");
                File anim = new File(c.getFilesDir(), "face.anim"); // an animated face, as picked (issue #68)
                if (anim.isFile()) addFile(z, anim, "files/face.anim");
                File animCrop = new File(c.getFilesDir(), "face.anim.crop"); // (where the bubble crops it)
                if (animCrop.isFile()) addFile(z, animCrop, "files/face.anim.crop");
            }
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Buddy");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
            Uri u = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new Exception("Couldn't write to Downloads.");
            try (OutputStream o = c.getContentResolver().openOutputStream(u); InputStream in = new FileInputStream(tmp)) {
                if (o == null) throw new Exception("Couldn't write to Downloads.");
                pump(in, o);
            }
            return name;
        } finally {
            tmp.delete();
        }
    }

    /**
     * Puts a backup's chats, appearance settings and pictures in place of this phone's, then restarts Buddy so they're
     * read fresh. Existing local credentials, pairings and security preferences stay intact; the MCP token is rotated.
     * Returns false when a Linux archive was excluded.
     */
    static boolean restore(Context c, Uri uri) throws Exception {
        runs.incrementAndGet();
        try {
            return restoreNow(c, uri);
        } finally {
            runs.decrementAndGet();
        }
    }

    private static boolean restoreNow(Context c, Uri uri) throws Exception {
        File staging = new File(c.getCacheDir(), "restore");
        Linux.deleteTree(staging);
        staging.mkdirs();
        try {
            boolean ok = false;
            String root = staging.getCanonicalPath() + File.separator;
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IllegalArgumentException(c.getString(R.string.backup_not_one));
                try (ZipInputStream z = new ZipInputStream(in)) {
                    for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                        if (e.isDirectory()) continue;
                        File out = new File(staging, e.getName());
                        if (!out.getCanonicalPath().startsWith(root)) continue;
                        out.getParentFile().mkdirs();
                        try (OutputStream o = new FileOutputStream(out)) {
                            pump(z, o);
                        }
                        if (e.getName().equals("buddy-backup.txt")) ok = true;
                    }
                }
            }
            if (!ok) throw new IllegalArgumentException(c.getString(R.string.backup_not_one));

            // Validate and filter allowlisted preferences before modifying local state.
            Map<String, Object> buddySettings = null;
            File buddyPrefsFile = new File(staging, "prefs/buddy.xml");
            if (buddyPrefsFile.isFile()) {
                String xml = new String(java.nio.file.Files.readAllBytes(buddyPrefsFile.toPath()), StandardCharsets.UTF_8);
                buddySettings = readAllowedPrefs(xml, "buddy");
            }
            Map<String, Object> sessionSettings = null;
            File sessionPrefsFile = new File(staging, "prefs/buddy_sessions.xml");
            if (sessionPrefsFile.isFile()) {
                String xml = new String(java.nio.file.Files.readAllBytes(sessionPrefsFile.toPath()), StandardCharsets.UTF_8);
                sessionSettings = readAllowedPrefs(xml, "buddy_sessions");
                Object legacyAll = sessionSettings.get("all");
                if (legacyAll instanceof String) {
                    sessionSettings.put("all", sanitizeLegacyChats((String) legacyAll));
                }
            }

            // Validate and sanitize in staging before replacing anything on the phone.
            File[] cs = new File(staging, "files/chats").listFiles();
            if (cs != null) for (File f : cs) if (f.isFile() && f.getName().endsWith(".json")) {
                JSONObject o = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                sanitizeChat(o);
                if (!f.getName().equals(o.getString("id") + ".json")) throw new JSONException("Chat ID mismatch");
                java.nio.file.Files.write(f.toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
            }

            // Linux archives are never extracted: they can overwrite credentials or executable configuration.
            File linux = new File(staging, "linux.tar.gz");
            File ocLinux = new File(staging, "linux-opencode.tar.gz");
            boolean skipped = linux.isFile() || ocLinux.isFile();

            File att = new File(staging, "files/attachments");
            if (att.isDirectory()) {
                File dest = new File(c.getFilesDir(), "attachments");
                dest.mkdirs();
                File[] fs = att.listFiles();
                if (fs != null) for (File f : fs) if (f.isFile()) copyFile(f, new File(dest, f.getName()));
            }
            File face = new File(staging, "files/face.png");
            if (face.isFile()) copyFile(face, new File(c.getFilesDir(), "face.png"));
            // the backup's animation with its picture, or none: this phone's old one mustn't play over the backup's picture
            File anim = new File(staging, "files/face.anim"), myAnim = new File(c.getFilesDir(), "face.anim");
            if (anim.isFile()) copyFile(anim, myAnim);
            else if (face.isFile()) myAnim.delete();
            File crop = new File(staging, "files/face.anim.crop"), myCrop = new File(c.getFilesDir(), "face.anim.crop");
            if (crop.isFile()) copyFile(crop, myCrop);
            else if (face.isFile()) myCrop.delete();

            // the chats are the backup's: its chat files (2.2.26 on), or none, and then the chats in its settings (before);
            // the chats in memory save nothing more until the restart, so they can't write over them
            ChatHub.get(c).sessions.freeze();
            File chats = new File(c.getFilesDir(), "chats");
            Linux.deleteTree(chats);
            chats.mkdirs();
            if (cs != null) for (File f : cs) if (f.isFile() && f.getName().endsWith(".json"))
                copyFile(f, new File(chats, f.getName()));

            // Credentials never come from the backup; rotate the control token and keep all non-allowlisted local prefs
            // (including security switches, app safety rules, pairings, providers and tokens).
            Prefs.rotateToken(c);
            if (buddySettings != null) {
                SharedPreferences sp = c.getSharedPreferences("buddy", Context.MODE_PRIVATE);
                SharedPreferences.Editor e = sp.edit();
                for (String k : SETTINGS.keySet()) {
                    if (buddySettings.containsKey(k)) put(e, k, buddySettings.get(k));
                    else e.remove(k);
                }
                if (!e.commit()) throw new IllegalStateException("Couldn't save settings");
            }
            SharedPreferences spSessions = c.getSharedPreferences("buddy_sessions", Context.MODE_PRIVATE);
            SharedPreferences.Editor se = spSessions.edit().clear();
            if (sessionSettings != null) {
                for (Map.Entry<String, Object> entry : sessionSettings.entrySet()) {
                    put(se, entry.getKey(), entry.getValue());
                }
            }
            if (!se.commit()) throw new IllegalStateException("Couldn't save chats");
            return !skipped;
        } finally {
            Linux.deleteTree(staging);
        }
    }

    /** Starts Buddy again in a new process, so the restored settings and chats are what it reads. */
    static void restart(Context c) {
        if (Prefs.exited(c)) return;
        Intent i = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(c, 0, i,
                android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_CANCEL_CURRENT);
        android.app.AlarmManager am = (android.app.AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        am.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 800, pi);
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /**
     * Strips privilege-bearing and auto-executing state from a restored chat: Linux/dev privileges,
     * approval overrides, per-chat allowed apps, phone-shell approval overrides, enabled tool overrides,
     * scheduled tasks, deferred agent messages and pending Auto retries.
     */
    private static void sanitizeChat(JSONObject o) throws JSONException {
        if (!o.getString("id").matches("[A-Za-z0-9_-]{1,64}")) throw new JSONException("Invalid chat ID");
        o.put("dev", false);
        o.remove("background");
        o.remove("approvals");
        o.remove("allowed");
        o.remove("shell_ask");
        o.remove("schedule");
        o.remove("later");
        for (String k : new String[]{"auto_prompt", "auto_steps", "auto_msg_at", "auto_files", "auto_tried",
                "auto_wait_at", "auto_tried_at"}) {
            o.remove(k);
        }
        JSONObject tl = o.optJSONObject("tools");
        if (tl != null) {
            JSONObject off = new JSONObject();
            for (Iterator<String> k = tl.keys(); k.hasNext(); ) {
                String n = k.next();
                if (!tl.optBoolean(n, true)) off.put(n, false);
            }
            o.put("tools", off);
        } else {
            o.remove("tools");
        }
    }

    /** Sanitizes pre-2.2.26 chats stored in buddy_sessions's legacy "all" JSON array. */
    private static String sanitizeLegacyChats(String json) throws JSONException {
        JSONArray chats = new JSONArray(json);
        for (int i = 0; i < chats.length(); i++) sanitizeChat(chats.getJSONObject(i));
        return chats.toString();
    }

    private static String allowedType(String prefs, String key) {
        if (key == null) return null;
        if ("buddy".equals(prefs)) return SETTINGS.get(key);
        return "current".equals(key) || "order".equals(key) || "all".equals(key) ? "string" : null;
    }

    /**
     * Parses only allowlisted keys (with expected scalar types) from a SharedPreferences XML file.
     * Rejects any XML with a DTD declaration.
     */
    private static Map<String, Object> readAllowedPrefs(String xml, String prefs) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        XmlPullParser p = Xml.newPullParser();
        p.setInput(new java.io.StringReader(xml));
        for (int event; (event = p.nextToken()) != XmlPullParser.END_DOCUMENT; ) {
            if (event == XmlPullParser.DOCDECL) throw new IllegalArgumentException("DTD in settings");
            if (event != XmlPullParser.START_TAG || p.getDepth() != 2) continue;
            String key = p.getAttributeValue(null, "name");
            String type = p.getName();
            String expected = allowedType(prefs, key);
            if (expected == null || !expected.equals(type)) continue;
            if ("string".equals(type)) {
                out.put(key, p.nextText());
                continue;
            }
            String val = p.getAttributeValue(null, "value");
            if (val == null) continue;
            try {
                if ("boolean".equals(type)) out.put(key, Boolean.parseBoolean(val));
                else if ("int".equals(type)) out.put(key, Integer.parseInt(val));
                else if ("long".equals(type)) out.put(key, Long.parseLong(val));
                else if ("float".equals(type)) out.put(key, Float.parseFloat(val));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** The same allowlist applies to export and to old or untrusted imports. Unknown settings stay out. */
    private static String settingsXml(String xml, String prefs) throws Exception {
        Map<String, Object> kept = readAllowedPrefs(xml, prefs);
        java.io.StringWriter out = new java.io.StringWriter();
        XmlSerializer w = Xml.newSerializer();
        w.setOutput(out);
        w.startDocument("UTF-8", true);
        w.startTag(null, "map");
        w.text("\n");
        for (Map.Entry<String, Object> e : kept.entrySet()) {
            String key = e.getKey();
            String type = allowedType(prefs, key);
            Object val = e.getValue();
            w.startTag(null, type).attribute(null, "name", key);
            if ("string".equals(type)) w.text((String) val);
            else w.attribute(null, "value", String.valueOf(val));
            w.endTag(null, type);
        }
        w.endTag(null, "map");
        w.endDocument();
        return out.toString();
    }

    private static void put(SharedPreferences.Editor e, String k, Object v) {
        if (v instanceof String) e.putString(k, (String) v);
        else if (v instanceof Boolean) e.putBoolean(k, (Boolean) v);
        else if (v instanceof Integer) e.putInt(k, (Integer) v);
        else if (v instanceof Long) e.putLong(k, (Long) v);
        else if (v instanceof Float) e.putFloat(k, (Float) v);
    }

    private static void addTree(ZipOutputStream z, File dir, String prefix) throws Exception {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) addTree(z, f, prefix + f.getName() + "/");
            else addFile(z, f, prefix + f.getName());
        }
    }

    private static void addFile(ZipOutputStream z, File f, String name) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        try (InputStream in = new FileInputStream(f)) {
            pump(in, z);
        }
        z.closeEntry();
    }

    /** in to out; neither is closed. */
    private static void pump(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static void copyFile(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            pump(in, out);
        }
    }
}
