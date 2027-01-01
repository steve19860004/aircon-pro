package tw.local.aircon.inbox;

import android.Manifest;
import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.provider.CalendarContract;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 讓「語音操控助手」（tw.local.voicectl）用講的查行程和客人，另外打開「可以新增」後才能排新行程。
 *   content://tw.local.aircon.voice/index                     一列 json（客人、待處理、保養日期）
 *   content://tw.local.aircon.voice/schedule?from=ms&to=ms    直接讀手機日曆，你在日曆 App 改過的也對得上
 *   content://tw.local.aircon.voice/busy?from=ms&to=ms        所有看得到的日曆，只給時間和標題，用來看有沒有撞期
 *   insert content://tw.local.aircon.voice/book               排一筆，回傳 /book/<日曆活動編號>，失敗回傳 /error/<原因>
 *   delete content://tw.local.aircon.voice/book/<編號>         只能刪掉用語音排的那些
 *
 * 這裡有電話和地址，所以除了看套件名稱，還要核對簽章；而且要使用者在設定裡打開才給（預設關）。
 */
public class VoiceAssistantProvider extends ContentProvider {
    static final String FILE = "voice_index.json";
    private static final String ALLOWED = "tw.local.voicectl";
    /** 用語音排的行程：日曆已經寫好，等 App 打開時再做成需求單 */
    static final String BOOKS = "voice_books.json";
    private static final Object LOCK = new Object();
    /** 語音操控助手正式簽章的 SHA-256 */
    private static final String CERT = "23037f4010d9a3b71005630bcdc987655d1be1aaa62699002b3136bc683ccc68";

    @Override public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        Context x = check();
        long id = Binder.clearCallingIdentity();
        try {
            String json = read(x);
            JSONObject o = json == null ? new JSONObject() : new JSONObject(json);
            if (!o.optBoolean("on")) return error("off");
            if ("/index".equals(uri.getPath())) {
                MatrixCursor c = new MatrixCursor(new String[]{"json"});
                c.addRow(new Object[]{json});
                return c;
            }
            if ("/schedule".equals(uri.getPath())) return schedule(x, o.optString("cal"), num(uri, "from"), num(uri, "to"));
            if ("/busy".equals(uri.getPath())) return o.optBoolean("write") ? schedule(x, "", num(uri, "from"), num(uri, "to")) : error("nowrite");
            return error("path");
        } catch (Exception e) {
            return error("fail");
        } finally {
            Binder.restoreCallingIdentity(id);
        }
    }

    /** 只放行自己和簽章正確的語音操控助手 */
    private Context check() {
        String caller = getCallingPackage();
        Context x = getContext();
        if (!x.getPackageName().equals(caller) && !(ALLOWED.equals(caller) && signed(x)))
            throw new SecurityException("只開放給語音操控助手");
        return x;
    }

    private static long num(Uri u, String k) { return Long.parseLong(u.getQueryParameter(k)); }

    private static Cursor error(String why) {
        MatrixCursor c = new MatrixCursor(new String[]{"error"});
        c.addRow(new Object[]{why});
        return c;
    }

    private Cursor schedule(Context x, String cal, long from, long to) {
        if (x.checkCallingOrSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return error("nocal");
        Uri.Builder b = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(b, from);
        ContentUris.appendId(b, to);
        // 只看 App 寫入的那個日曆，節日、生日不混進來
        boolean one = cal != null && cal.matches("[0-9]+");
        String where = CalendarContract.Instances.VISIBLE + "=1" + (one ? " AND " + CalendarContract.Instances.CALENDAR_ID + "=" + cal : "");
        MatrixCursor out = new MatrixCursor(new String[]{"begin", "end", "allDay", "title", "loc", "phone"});
        try (Cursor c = x.getContentResolver().query(b.build(), new String[]{CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.TITLE, CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.DESCRIPTION}, where, null, CalendarContract.Instances.BEGIN)) {
            while (c != null && c.moveToNext() && out.getCount() < 100)
                out.addRow(new Object[]{c.getLong(0), c.getLong(1), c.getInt(2), c.getString(3), c.getString(4), phone(c.getString(5))});
        }
        return out;
    }

    /** 從「電話：0912-345-678」這行抓電話 */
    static String phone(String desc) {
        if (desc == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("電話[：:]\\s*([+0-9][0-9\\-() #]{6,20})").matcher(desc);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String read(Context x) throws Exception { return read(x, FILE); }

    private static String read(Context x, String name) throws Exception {
        File f = new File(x.getFilesDir(), name);
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int n = 0;
            while (n < buf.length) { int r = in.read(buf, n, buf.length - n); if (r < 0) break; n += r; }
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean signed(Context x) {
        try {
            PackageManager pm = x.getPackageManager();
            byte[] want = new byte[32];
            for (int i = 0; i < 32; i++) want[i] = (byte) Integer.parseInt(CERT.substring(i * 2, i * 2 + 2), 16);
            if (Build.VERSION.SDK_INT >= 28) return pm.hasSigningCertificate(ALLOWED, want, PackageManager.CERT_INPUT_SHA256);
            PackageInfo p = pm.getPackageInfo(ALLOWED, PackageManager.GET_SIGNATURES);
            for (Signature s : p.signatures)
                if (!MessageDigest.isEqual(want, MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))) return false;
            return p.signatures.length > 0;
        } catch (Exception e) { return false; }
    }

    @Override public String getType(Uri uri) { return null; }

    // ---------- 排新行程 ----------

    @Override
    public Uri insert(Uri uri, ContentValues v) {
        Context x = check();
        long id = Binder.clearCallingIdentity();
        try {
            if (!"/book".equals(uri.getPath()) || v == null) return fail(uri, "path");
            String json = read(x);
            JSONObject o = json == null ? new JSONObject() : new JSONObject(json);
            if (!o.optBoolean("on")) return fail(uri, "off");
            if (!o.optBoolean("write")) return fail(uri, "nowrite");
            if (x.checkCallingOrSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED) return fail(uri, "nocal");
            Long a = v.getAsLong("start"), z = v.getAsLong("end");
            long now = System.currentTimeMillis();
            if (a == null || z == null || z <= a || z - a > 24 * 3600_000L || a < now - 24 * 3600_000L || a > now + 400L * 24 * 3600_000L) return fail(uri, "time");
            String name = text(v, "name", 30), phone = text(v, "phone", 30), addr = text(v, "addr", 120), what = text(v, "what", 60), raw = text(v, "raw", 300), svc = text(v, "svc", 12);
            if (name.isEmpty()) return fail(uri, "name");
            long cal = calendar(x, o.optString("cal"));
            if (cal < 0) return fail(uri, "nocalendar");
            String desc = (phone.isEmpty() ? "" : "電話：" + phone + "\n") + (addr.isEmpty() ? "" : "地址：" + addr + "\n導航：https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(addr) + "\n")
                    + (raw.isEmpty() ? "" : "原話：" + raw + "\n") + "（用說的排的）";
            long ev = event(x, cal, "【預約】" + name + (what.isEmpty() ? "" : "｜" + what), desc, addr, a, z);
            if (ev < 0) return fail(uri, "write");
            JSONObject b = new JSONObject().put("id", ev).put("made", now).put("start", a).put("end", z).put("name", name).put("phone", phone)
                    .put("addr", addr).put("what", what).put("svc", svc).put("raw", raw).put("units", text(v, "units", 3));
            synchronized (LOCK) {
                org.json.JSONArray old = books(x), all = new org.json.JSONArray();
                for (int i = 0; i < old.length(); i++) if (now - old.getJSONObject(i).optLong("made") < 60L * 24 * 3600_000L) all.put(old.getJSONObject(i));
                write(x, all.put(b));
            }
            return uri.buildUpon().path("/book/" + ev).build();
        } catch (Exception e) {
            return fail(uri, "fail");
        } finally {
            Binder.restoreCallingIdentity(id);
        }
    }

    /** 取消剛剛排的：只刪得掉用語音排、而且還記在清單裡的 */
    @Override
    public int delete(Uri uri, String s, String[] a) {
        Context x = check();
        long id = Binder.clearCallingIdentity();
        try {
            if (!uri.getPath().matches("/book/[0-9]+")) return 0;
            String json = read(x);
            if (json == null || !new JSONObject(json).optBoolean("write")) return 0;
            long ev = ContentUris.parseId(uri);
            synchronized (LOCK) {
                org.json.JSONArray all = books(x);
                for (int i = 0; i < all.length(); i++) {
                    JSONObject b = all.getJSONObject(i);
                    if (b.optLong("id") != ev || b.optBoolean("del")) continue;
                    x.getContentResolver().delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, ev), null, null);
                    b.put("del", true);
                    write(x, all);
                    return 1;
                }
            }
            return 0;
        } catch (Exception e) {
            return 0;
        } finally {
            Binder.restoreCallingIdentity(id);
        }
    }

    private static Uri fail(Uri u, String why) { return u.buildUpon().path("/error/" + why).build(); }

    private static String text(ContentValues v, String k, int max) {
        String s = v.getAsString(k);
        s = s == null ? "" : s.replace('\n', ' ').trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    static org.json.JSONArray books(Context x) {
        synchronized (LOCK) {
            try { String s = read(x, BOOKS); return s == null ? new org.json.JSONArray() : new org.json.JSONArray(s); }
            catch (Exception e) { return new org.json.JSONArray(); }
        }
    }

    private static void write(Context x, org.json.JSONArray a) throws Exception {
        File f = new File(x.getFilesDir(), BOOKS), t = new File(x.getFilesDir(), BOOKS + ".tmp");
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(t)) { o.write(a.toString().getBytes(StandardCharsets.UTF_8)); }
        if (!t.renameTo(f)) { f.delete(); if (!t.renameTo(f)) throw new java.io.IOException("rename"); }
    }

    /** 設定裡選的日曆；沒選過或已經不在了，就用手機的主要 Google 日曆 */
    private static long calendar(Context x, String want) {
        long google = -1, any = -1;
        try (Cursor c = x.getContentResolver().query(CalendarContract.Calendars.CONTENT_URI, new String[]{CalendarContract.Calendars._ID, CalendarContract.Calendars.ACCOUNT_TYPE,
                CalendarContract.Calendars.IS_PRIMARY}, CalendarContract.Calendars.VISIBLE + "=1 AND " + CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL + ">=" + CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR, null, null)) {
            while (c != null && c.moveToNext()) {
                long id = c.getLong(0);
                if (String.valueOf(id).equals(want)) return id;
                if ("com.google".equals(c.getString(1)) && (google < 0 || c.getInt(2) == 1)) google = id;
                if (any < 0) any = id;
            }
        }
        return google >= 0 ? google : any;
    }

    private static long event(Context x, long cal, String title, String desc, String loc, long a, long z) {
        for (int k = 0; k < 2; k++) { // 有些手機的日曆會拒絕完整欄位，再用最少欄位試一次
            try {
                ContentValues v = new ContentValues();
                v.put(CalendarContract.Events.CALENDAR_ID, cal);
                v.put(CalendarContract.Events.TITLE, title);
                v.put(CalendarContract.Events.DTSTART, a);
                v.put(CalendarContract.Events.DTEND, z);
                v.put(CalendarContract.Events.EVENT_TIMEZONE, "Asia/Taipei");
                v.put(CalendarContract.Events.DESCRIPTION, desc);
                v.put(CalendarContract.Events.EVENT_LOCATION, loc);
                if (k == 0) v.put(CalendarContract.Events.HAS_ALARM, 1);
                Uri u = x.getContentResolver().insert(CalendarContract.Events.CONTENT_URI, v);
                if (u == null) continue;
                long id = ContentUris.parseId(u);
                try {
                    ContentValues r = new ContentValues();
                    r.put(CalendarContract.Reminders.EVENT_ID, id);
                    r.put(CalendarContract.Reminders.MINUTES, 60);
                    r.put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT);
                    x.getContentResolver().insert(CalendarContract.Reminders.CONTENT_URI, r);
                } catch (Exception ignored) { }
                return id;
            } catch (Exception ignored) { }
        }
        return -1;
    }

    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
