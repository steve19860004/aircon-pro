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
 * 讓「語音操控助手」（tw.local.voicectl）用講的查行程和客人。唯讀。
 *   content://tw.local.aircon.voice/index                     一列 json（客人、待處理、保養日期）
 *   content://tw.local.aircon.voice/schedule?from=ms&to=ms    直接讀手機日曆，你在日曆 App 改過的也對得上
 *
 * 這裡有電話和地址，所以除了看套件名稱，還要核對簽章；而且要使用者在設定裡打開才給（預設關）。
 */
public class VoiceAssistantProvider extends ContentProvider {
    static final String FILE = "voice_index.json";
    private static final String ALLOWED = "tw.local.voicectl";
    /** 語音操控助手正式簽章的 SHA-256 */
    private static final String CERT = "23037f4010d9a3b71005630bcdc987655d1be1aaa62699002b3136bc683ccc68";

    @Override public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        String caller = getCallingPackage();
        Context x = getContext();
        if (!x.getPackageName().equals(caller) && !(ALLOWED.equals(caller) && signed(x)))
            throw new SecurityException("只開放給語音操控助手");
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
            return error("path");
        } catch (Exception e) {
            return error("fail");
        } finally {
            Binder.restoreCallingIdentity(id);
        }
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

    private static String read(Context x) throws Exception {
        File f = new File(x.getFilesDir(), FILE);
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
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
