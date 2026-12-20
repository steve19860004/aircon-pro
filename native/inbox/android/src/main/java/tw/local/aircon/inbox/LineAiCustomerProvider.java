package tw.local.aircon.inbox;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * 讓「LINE AI 回覆」（tw.local.lineai）擬稿時查客人的紀錄。
 * 網址：content://tw.local.aircon.lineai/customer?name=<LINE 顯示名稱>
 *       content://tw.local.aircon.lineai/all（全部摘要，欄位 name、context；給 LINE AI 回覆同步到電腦版用）
 * 回傳一欄 context：例如「王小姐（內湖區）是老客戶，冷氣 2 台：客廳 日立（上次保養 2026-03-02…）」
 *
 * 限制：只有 tw.local.lineai 能讀；唯讀；內容是 App 裡設定「讓 LINE AI 回覆擬稿時參考客戶資料」打開時才有，
 * 而且不含電話和完整地址（摘要在網頁端就先整理好了）。
 */
public class LineAiCustomerProvider extends ContentProvider {
    static final String FILE = "lineai_customers.json";
    private static final String ALLOWED = "tw.local.lineai";

    @Override public boolean onCreate() { return true; }

    /** 拿掉空白、表情符號和標點，只留中英文數字來比對名稱。 */
    private static String norm(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        s.codePoints().forEach(cp -> { if (Character.isLetterOrDigit(cp)) b.appendCodePoint(Character.toLowerCase(cp)); });
        return b.toString();
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        String caller = getCallingPackage();
        if (!ALLOWED.equals(caller) && !getContext().getPackageName().equals(caller))
            throw new SecurityException("只開放給 LINE AI 回覆");
        if ("/all".equals(uri.getPath())) {
            MatrixCursor all = new MatrixCursor(new String[]{"name", "context"});
            try {
                JSONArray a = readAll();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    if (!o.optString("n").isEmpty() && !o.optString("t").isEmpty()) all.addRow(new Object[]{o.optString("n"), o.optString("t")});
                }
            } catch (Exception ignored) { }
            return all;
        }
        MatrixCursor c = new MatrixCursor(new String[]{"context"});
        String want = norm(uri.getQueryParameter("name"));
        if (want.isEmpty()) return c;
        try {
            JSONArray a = readAll();
            String best = null; int bestScore = 0;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                String n = norm(o.optString("n"));
                if (n.length() < 2) continue;
                int score = 0;
                if (n.equals(want)) score = 1000;
                else if (want.contains(n) || n.contains(want)) score = Math.min(n.length(), want.length()) >= 2 ? 100 + Math.min(n.length(), want.length()) : 0;
                if (score > bestScore) { bestScore = score; best = o.optString("t"); }
            }
            if (best != null && !best.isEmpty()) c.addRow(new Object[]{best});
        } catch (Exception ignored) { }
        return c;
    }

    private JSONArray readAll() throws Exception {
        File f = new File(getContext().getFilesDir(), FILE);
        if (!f.exists()) return new JSONArray();
        byte[] buf;
        try (FileInputStream in = new FileInputStream(f)) { buf = new byte[(int) f.length()]; int n = 0; while (n < buf.length) { int r = in.read(buf, n, buf.length - n); if (r < 0) break; n += r; } }
        return new JSONArray(new String(buf, StandardCharsets.UTF_8));
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
