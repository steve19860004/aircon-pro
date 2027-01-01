package tw.local.aircon.inbox;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.content.ContentValues;
import android.provider.CalendarContract;
import android.provider.DocumentsContract;
import android.provider.Telephony;
import android.util.Base64;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 冷氣師傅助手的「自動收件匣」原生功能（免 Root）：
 * 1. readSms：讀收到的簡訊（需要使用者同意「簡訊」權限）
 * 2. pickFolder / listFolder / readFile：讓師傅選一次通話錄音資料夾（系統資料夾選擇器，
 *    不需要「所有檔案存取」權限），之後列出新錄音、讀檔送去轉文字
 * 3. 手機日曆：listCalendars / findEvents / insertEvent（直接寫進手機上同步的 Google 日曆）
 * 4. lineMessages：讀「LINE AI 回覆」訊息備份裡的報修訊息
 * 5. saveLineAiIndex：把客戶摘要存到 App 私有資料夾，給 LineAiCustomerProvider 回答「LINE AI 回覆」的查詢
 */
@CapacitorPlugin(
    name = "Inbox",
    permissions = {
        @Permission(alias = "sms", strings = { Manifest.permission.READ_SMS }),
        @Permission(alias = "calendar", strings = { Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR })
    }
)
public class InboxPlugin extends Plugin {

    /** 網頁傳來的數字。Capacitor 的 getLong 只認得很大的數字，像日曆編號 3 這種小數字會被當成沒填，所以自己讀。 */
    private static long num(PluginCall call, String key) {
        Object v = call.getData().opt(key);
        if (v instanceof Number) return ((Number) v).longValue();
        try { return v == null ? 0L : Long.parseLong(v.toString().trim()); } catch (NumberFormatException e) { return 0L; }
    }

    /** 寫完再讀一次，確定行程真的在那本日曆裡 */
    private static boolean saved(ContentResolver cr, long id, long cal) {
        try (Cursor c = cr.query(android.content.ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id),
                new String[]{ CalendarContract.Events.CALENDAR_ID }, null, null, null)) {
            return c != null && c.moveToFirst() && c.getLong(0) == cal;
        } catch (Exception e) { return false; }
    }

    // ---------- 簡訊 ----------
    @PluginMethod
    public void readSms(PluginCall call) {
        if (getPermissionState("sms") != PermissionState.GRANTED) {
            requestPermissionForAlias("sms", call, "smsPermCb");
            return;
        }
        doReadSms(call);
    }

    @PluginMethod
    public void smsPermission(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", getPermissionState("sms") == PermissionState.GRANTED);
        call.resolve(r);
    }

    @PermissionCallback
    private void smsPermCb(PluginCall call) {
        if (getPermissionState("sms") == PermissionState.GRANTED) doReadSms(call);
        else call.reject("沒有讀取簡訊的權限", "DENIED");
    }

    private void doReadSms(PluginCall call) {
        final long since = num(call, "since");
        final int limit = call.getInt("limit", 200);
        new Thread(() -> {
            JSArray arr = new JSArray();
            String[] cols = { Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE };
            try (Cursor c = getContext().getContentResolver().query(Telephony.Sms.Inbox.CONTENT_URI, cols,
                    Telephony.Sms.DATE + ">?", new String[] { String.valueOf(since) }, Telephony.Sms.DATE + " DESC")) {
                while (c != null && c.moveToNext() && arr.length() < limit) {
                    JSObject o = new JSObject();
                    o.put("id", c.getLong(0));
                    o.put("from", c.getString(1));
                    o.put("body", c.getString(2));
                    o.put("date", c.getLong(3));
                    arr.put(o);
                }
                JSObject r = new JSObject();
                r.put("items", arr);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("讀簡訊失敗：" + e.getMessage());
            }
        }).start();
    }

    // ---------- 錄音資料夾 ----------
    @PluginMethod
    public void pickFolder(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, i, "folderPicked");
    }

    @ActivityCallback
    private void folderPicked(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            call.reject("沒有選資料夾", "CANCEL");
            return;
        }
        Uri u = result.getData().getData();
        try {
            getContext().getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) { }
        JSObject r = new JSObject();
        r.put("uri", u.toString());
        String id = DocumentsContract.getTreeDocumentId(u);
        r.put("name", id.contains(":") ? id.substring(id.indexOf(':') + 1) : id);
        call.resolve(r);
    }

    /** 列出資料夾（含往下 3 層子資料夾）裡的音訊檔，只回傳修改時間晚於 since 的。 */
    @PluginMethod
    public void listFolder(PluginCall call) {
        final String uri = call.getString("uri");
        final long since = num(call, "since");
        if (uri == null) { call.reject("缺少資料夾"); return; }
        new Thread(() -> {
            try {
                Uri tree = Uri.parse(uri);
                JSArray out = new JSArray();
                java.util.ArrayList<JSObject> all = new java.util.ArrayList<>();
                walk(getContext().getContentResolver(), tree, DocumentsContract.getTreeDocumentId(tree), since, 0, out, all);
                JSObject r = new JSObject();
                r.put("items", out);
                // 檢查用：資料夾裡讀得到幾個檔案、最新的 10 個是什麼（不管時間和類型）
                all.sort((a, b) -> Long.compare(b.optLong("modified", 0), a.optLong("modified", 0)));
                JSArray newest = new JSArray();
                for (int k = 0; k < Math.min(10, all.size()); k++) newest.put(all.get(k));
                r.put("total", all.size());
                r.put("newest", newest);
                call.resolve(r);
            } catch (SecurityException e) {
                call.reject("沒有這個資料夾的權限了，請重新選一次錄音資料夾", "NOPERM");
            } catch (Exception e) {
                call.reject("讀資料夾失敗：" + e.getMessage());
            }
        }).start();
    }

    private void walk(ContentResolver cr, Uri tree, String docId, long since, int depth, JSArray out, java.util.List<JSObject> all) {
        if (depth > 3 || out.length() > 500 || all.size() > 3000) return;
        Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = { DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED };
        try (Cursor c = cr.query(kids, cols, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
                long size = c.isNull(3) ? 0 : c.getLong(3), mod = c.isNull(4) ? 0 : c.getLong(4);
                if (mod > 0 && mod < 100000000000L) mod *= 1000; // 有些系統給的是秒，不是毫秒
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walk(cr, tree, id, since, depth + 1, out, all);
                    continue;
                }
                JSObject f = new JSObject();
                f.put("name", name); f.put("mime", mime); f.put("size", size); f.put("modified", mod);
                f.put("audio", isAudio(name, mime));
                all.add(f);
                // 修改時間讀不到（0）的也收進來，交給 App 用檔名上的日期判斷
                if ((mod > since || mod == 0) && isAudio(name, mime)) {
                    JSObject o = new JSObject();
                    o.put("uri", DocumentsContract.buildDocumentUriUsingTree(tree, id).toString());
                    o.put("name", name);
                    o.put("mime", mime);
                    o.put("size", size);
                    o.put("modified", mod);
                    out.put(o);
                }
            }
        }
    }

    private static boolean isAudio(String name, String mime) {
        if (mime != null && mime.startsWith("audio/")) return true;
        String n = name == null ? "" : name.toLowerCase();
        return n.endsWith(".m4a") || n.endsWith(".mp3") || n.endsWith(".amr") || n.endsWith(".aac")
            || n.endsWith(".wav") || n.endsWith(".ogg") || n.endsWith(".3gp") || n.endsWith(".opus");
    }

    /** 讀檔成 base64（給 Gemini 轉文字）。 */
    @PluginMethod
    public void readFile(PluginCall call) {
        final String uri = call.getString("uri");
        final int max = call.getInt("maxBytes", 18 * 1024 * 1024);
        if (uri == null) { call.reject("缺少檔案"); return; }
        new Thread(() -> {
            try {
                Uri u = Uri.parse(uri);
                ContentResolver cr = getContext().getContentResolver();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (InputStream in = cr.openInputStream(u)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bo.write(buf, 0, n);
                        if (bo.size() > max) { call.reject("錄音檔太大（超過 18MB）", "TOOBIG"); return; }
                    }
                }
                JSObject r = new JSObject();
                String mime = cr.getType(u);
                r.put("mime", mime == null ? "audio/mpeg" : mime);
                r.put("b64", Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP));
                call.resolve(r);
            } catch (Exception e) {
                call.reject("讀錄音檔失敗：" + e.getMessage());
            }
        }).start();
    }

    // ---------- 手機日曆（CalendarContract，會自動同步到 Google 日曆） ----------
    private boolean calOk(PluginCall call, String cb) {
        if (getPermissionState("calendar") == PermissionState.GRANTED) return true;
        requestPermissionForAlias("calendar", call, cb);
        return false;
    }

    @PermissionCallback
    private void calPermCb(PluginCall call) {
        if (getPermissionState("calendar") != PermissionState.GRANTED) { call.reject("沒有日曆權限", "DENIED"); return; }
        String m = call.getMethodName();
        if ("listCalendars".equals(m)) listCalendars(call);
        else if ("findEvents".equals(m)) findEvents(call);
        else if ("insertEvent".equals(m)) insertEvent(call);
    }

    @PluginMethod
    public void listCalendars(PluginCall call) {
        if (!calOk(call, "calPermCb")) return;
        String[] cols = { CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME, CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL };
        JSArray arr = new JSArray();
        try (Cursor c = getContext().getContentResolver().query(CalendarContract.Calendars.CONTENT_URI, cols,
                CalendarContract.Calendars.VISIBLE + "=1", null, null)) {
            while (c != null && c.moveToNext()) {
                if (c.getInt(5) < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) continue;
                JSObject o = new JSObject();
                o.put("id", c.getLong(0));
                o.put("name", c.getString(1));
                o.put("account", c.getString(2));
                o.put("google", "com.google".equals(c.getString(3)));
                o.put("primary", c.getInt(4) == 1);
                arr.put(o);
            }
            JSObject r = new JSObject();
            r.put("items", arr);
            call.resolve(r);
        } catch (Exception e) { call.reject("讀日曆失敗：" + e.getMessage()); }
    }

    /** 列出 [start,end) 之間所有看得到的日曆的行程（毫秒）。 */
    @PluginMethod
    public void findEvents(PluginCall call) {
        if (!calOk(call, "calPermCb")) return;
        long a = num(call, "start"), z = num(call, "end");
        Uri.Builder b = CalendarContract.Instances.CONTENT_URI.buildUpon();
        android.content.ContentUris.appendId(b, a);
        android.content.ContentUris.appendId(b, z);
        String[] cols = { CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.AVAILABILITY };
        JSArray arr = new JSArray();
        try (Cursor c = getContext().getContentResolver().query(b.build(), cols,
                CalendarContract.Instances.VISIBLE + "=1", null, CalendarContract.Instances.BEGIN)) {
            while (c != null && c.moveToNext()) {
                if (c.getInt(4) == CalendarContract.Events.AVAILABILITY_FREE) continue;
                JSObject o = new JSObject();
                o.put("title", c.getString(0));
                o.put("start", c.getLong(1));
                o.put("end", c.getLong(2));
                o.put("allDay", c.getInt(3) == 1);
                arr.put(o);
            }
            JSObject r = new JSObject();
            r.put("items", arr);
            call.resolve(r);
        } catch (Exception e) { call.reject("讀行程失敗：" + e.getMessage()); }
    }

    @PluginMethod
    public void insertEvent(PluginCall call) {
        if (!calOk(call, "calPermCb")) return;
        ContentResolver cr = getContext().getContentResolver();
        long cal = num(call, "calendarId"), a = num(call, "start"), z = num(call, "end");
        String title = call.getString("title", ""), desc = call.getString("desc", ""), loc = call.getString("loc", "");
        if (cal <= 0 || a <= 0 || z <= a) { call.reject("寫入日曆失敗：日曆或時間不正確", "CALFAIL"); return; }
        Uri u = null;
        Exception first = null;
        // 先用完整欄位寫；有些手機的日曆資料庫會拒絕（SQLiteException），再用最少欄位重試一次
        for (int attempt = 0; attempt < 2 && u == null; attempt++) {
            try {
                ContentValues v = new ContentValues();
                v.put(CalendarContract.Events.CALENDAR_ID, cal);
                v.put(CalendarContract.Events.TITLE, title);
                v.put(CalendarContract.Events.DTSTART, a);
                v.put(CalendarContract.Events.DTEND, z);
                v.put(CalendarContract.Events.EVENT_TIMEZONE, attempt == 0 ? "Asia/Taipei" : java.util.TimeZone.getDefault().getID());
                v.put(CalendarContract.Events.DESCRIPTION, desc);
                v.put(CalendarContract.Events.EVENT_LOCATION, loc);
                if (attempt == 0) v.put(CalendarContract.Events.HAS_ALARM, 1);
                u = cr.insert(CalendarContract.Events.CONTENT_URI, v);
            } catch (Exception e) {
                if (first == null) first = e;
            }
        }
        if (u == null) {
            call.reject("寫入日曆失敗：" + (first == null ? "手機日曆沒有接受這筆行程" : first.toString()), "CALFAIL");
            return;
        }
        long id = Long.parseLong(u.getLastPathSegment());
        if (!saved(cr, id, cal)) { call.reject("寫入日曆失敗：寫完找不到這筆行程", "CALFAIL"); return; }
        try { // 提醒寫不進去不影響行程本身
            ContentValues rv = new ContentValues();
            rv.put(CalendarContract.Reminders.EVENT_ID, id);
            rv.put(CalendarContract.Reminders.MINUTES, call.getInt("remind", 60));
            rv.put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT);
            cr.insert(CalendarContract.Reminders.CONTENT_URI, rv);
        } catch (Exception ignored) { }
        JSObject r = new JSObject();
        r.put("id", id);
        call.resolve(r);
    }

    /** 備援：打開手機日曆 App 的「新增活動」畫面（已填好），師傅按儲存即可。不需要日曆權限。 */
    @PluginMethod
    public void openInsert(PluginCall call) {
        try {
            Intent i = new Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, num(call, "start"))
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, num(call, "end"))
                .putExtra(CalendarContract.Events.TITLE, call.getString("title", ""))
                .putExtra(CalendarContract.Events.DESCRIPTION, call.getString("desc", ""))
                .putExtra(CalendarContract.Events.EVENT_LOCATION, call.getString("loc", ""))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("打不開日曆 App：" + e.toString());
        }
    }

    // ---------- LINE AI 回覆轉來的訊息 ----------
    /** 讀「LINE AI 回覆」訊息備份裡的報修訊息（要在 LINE AI 回覆 ⑦ 打開開關）。 */
    @PluginMethod
    public void lineMessages(PluginCall call) {
        final long since = num(call, "since");
        new Thread(() -> {
            JSObject r = new JSObject();
            JSArray arr = new JSArray();
            Uri u = Uri.parse("content://tw.local.lineai.repairmsgs/messages?since=" + since);
            try (Cursor c = getContext().getContentResolver().query(u, null, null, null, null)) {
                if (c == null) { r.put("installed", false); r.put("items", arr); call.resolve(r); return; }
                while (c.moveToNext()) {
                    JSObject o = new JSObject();
                    o.put("time", c.getLong(0));
                    o.put("sender", c.getString(1));
                    o.put("text", c.getString(2));
                    arr.put(o);
                }
                r.put("installed", true);
                r.put("items", arr);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("讀不到 LINE AI 回覆的備份：" + e.getMessage(), "LINEAI");
            }
        }).start();
    }

    // ---------- 給 LINE AI 回覆的客戶摘要 ----------
    @PluginMethod
    public void saveLineAiIndex(PluginCall call) { saveFile(call, LineAiCustomerProvider.FILE, "[]"); }

    /** 給「語音操控助手」查的客人、待處理和保養日期；設定關掉時只存 {on:false}。 */
    @PluginMethod
    public void saveVoiceIndex(PluginCall call) { saveFile(call, VoiceAssistantProvider.FILE, "{}"); }

    /** 用語音操控助手排的行程（日曆已經寫好），讓 App 做成需求單 */
    @PluginMethod
    public void voiceBooks(PluginCall call) {
        JSObject r = new JSObject();
        r.put("items", VoiceAssistantProvider.books(getContext()));
        call.resolve(r);
    }

    private void saveFile(PluginCall call, String name, String empty) {
        final String json = call.getString("json", empty);
        new Thread(() -> {
            try {
                java.io.File f = new java.io.File(getContext().getFilesDir(), name);
                java.io.File tmp = new java.io.File(getContext().getFilesDir(), name + ".tmp");
                try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) { o.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
                call.resolve();
            } catch (Exception e) {
                call.reject("存摘要失敗：" + e.getMessage());
            }
        }).start();
    }
}
