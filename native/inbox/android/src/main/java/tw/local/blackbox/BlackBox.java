package tw.local.blackbox;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.ApplicationExitInfo;
import android.app.usage.UsageStatsManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 黑盒子：記下這個 App 幾點、被什麼原因關掉，以及無障礙／通知讀取什麼時候被系統關掉。
 *
 * - 只有這一個檔案，不需要其他套件；在 AndroidManifest 登記 BlackBox$Init 和 BlackBox$Screen 就會自己運作。
 * - 關閉原因來自 Android 系統自己留的紀錄（Android 11 以上），App 被強制停止、來不及寫紀錄時也查得到。
 * - 紀錄只存在手機的 App 私有資料夾，不會上傳。
 * - 只負責記錄；自動恢復在 Guard.java，有登記 Guard$Tick 的 App 才有。
 *
 * 所有 App 共用同一份，要改請一起改。版本：1
 */
public final class BlackBox {

    private BlackBox() {}

    // ───────────────────────── 對外 ─────────────────────────

    /** 打開紀錄畫面。 */
    public static void open(Context c) {
        try {
            Intent i = new Intent(c, Screen.class);
            if (!(c instanceof Activity)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(c, "黑盒子打不開：" + t.getClass().getSimpleName(), Toast.LENGTH_LONG).show();
        }
    }

    /** App 想自己加一筆紀錄時用（例：「自動恢復：無障礙已重新打開」）。 */
    public static void note(Context c, String text) {
        final Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        final long now = System.currentTimeMillis();
        post(() -> append(app, new Rec(now, "note", text)));
    }

    // ───────────────────────── 紀錄本體 ─────────────────────────

    static final int MAX_LINES = 400;
    private static final String FILE = "blackbox.log";
    private static final String SP = "blackbox";
    private static final Object LOCK = new Object();
    private static Handler worker;

    static final class Rec {
        final long at; final String type; final String text;
        Rec(long at, String type, String text) { this.at = at; this.type = type; this.text = clean(text); }
    }

    private static String clean(String s) { return s == null ? "" : s.replace('\n', ' ').replace('\t', ' ').trim(); }

    static synchronized void post(Runnable r) {
        if (worker == null) {
            HandlerThread t = new HandlerThread("blackbox");
            t.start();
            worker = new Handler(t.getLooper());
        }
        worker.post(() -> { try { r.run(); } catch (Throwable ignored) { } });
    }

    static SharedPreferences sp(Context c) { return c.getSharedPreferences(SP, Context.MODE_PRIVATE); }

    private static File file(Context c) { return new File(c.getFilesDir(), FILE); }

    static List<Rec> read(Context c) {
        List<Rec> out = new ArrayList<>();
        synchronized (LOCK) {
            File f = file(c);
            if (!f.exists()) return out;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                for (String line; (line = br.readLine()) != null; ) {
                    String[] p = line.split("\t", 3);
                    if (p.length < 3) continue;
                    try { out.add(new Rec(Long.parseLong(p[0]), p[1], p[2])); } catch (NumberFormatException ignored) { }
                }
            } catch (Throwable ignored) { }
        }
        return out;
    }

    static void append(Context c, Rec... recs) {
        if (recs.length == 0) return;
        synchronized (LOCK) {
            List<Rec> all = read(c);
            all.addAll(Arrays.asList(recs));
            write(c, all);
        }
    }

    private static void write(Context c, List<Rec> all) {
        // 系統的關閉紀錄是事後補讀的，時間會比較早，所以每次都照時間排好
        Collections.sort(all, (a, b) -> Long.compare(a.at, b.at));
        int from = Math.max(0, all.size() - MAX_LINES);
        StringBuilder sb = new StringBuilder();
        for (Rec r : all.subList(from, all.size())) sb.append(r.at).append('\t').append(r.type).append('\t').append(r.text).append('\n');
        File f = file(c), tmp = new File(c.getFilesDir(), FILE + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) { return; }
        if (!tmp.renameTo(f)) tmp.delete();
    }

    static void clear(Context c) { synchronized (LOCK) { file(c).delete(); } }

    // ───────────────────────── 啟動時收集 ─────────────────────────

    /** App 程式一啟動就執行（由 Init 呼叫）。 */
    static void start(Context app) {
        catchCrash(app);
        final long now = System.currentTimeMillis();
        post(() -> {
            collect(app, now);
            watchSwitches(app);
            addShortcut(app);
            Guard.onProcessStart(app);
        });
    }

    static void collect(Context c, long now) {
        SharedPreferences sp = sp(c);
        SharedPreferences.Editor e = sp.edit();
        List<Rec> add = new ArrayList<>();
        boolean first = !sp.contains("first");
        if (first) { e.putLong("first", now); add.add(new Rec(now, "note", "黑盒子開始記錄")); }

        // 重開機
        int boot = Settings.Global.getInt(c.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        int oldBoot = sp.getInt("boot", -1);
        boolean rebooted = boot >= 0 && oldBoot >= 0 && boot != oldBoot;
        if (rebooted) add.add(new Rec(now - android.os.SystemClock.elapsedRealtime(), "boot", "手機重新開機"));
        if (boot >= 0) e.putInt("boot", boot);

        // App 更新
        try {
            String ver = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            String old = sp.getString("ver", null);
            if (old != null && !old.equals(ver)) add.add(new Rec(now, "update", "App 更新：" + old + " → " + ver));
            e.putString("ver", ver);
        } catch (Throwable ignored) { }

        // 系統留的關閉紀錄
        long since = sp.getLong("lastExit", 0L), newest = since;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
                for (ApplicationExitInfo x : am.getHistoricalProcessExitReasons(c.getPackageName(), 0, 0)) {
                    if (x.getTimestamp() <= since) continue;
                    newest = Math.max(newest, x.getTimestamp());
                    String proc = x.getProcessName();
                    String part = proc != null && !proc.equals(c.getPackageName()) ? "（副程式 " + proc.replace(c.getPackageName(), "") + "）" : "";
                    String d = clean(redact(x.getDescription()));
                    add.add(new Rec(x.getTimestamp(), exitType(x.getReason(), d), exitText(x.getReason(), x.getStatus(), d) + part
                            + (d.isEmpty() ? "" : "｜系統說明：" + cut(d, 160))));
                }
            } catch (Throwable ignored) { }
        }
        e.putLong("lastExit", newest);

        // 這次啟動：是被什麼叫起來的、之前是不是停在「強制停止」狀態
        add.add(new Rec(now, "start", "App 啟動" + startDetail(c)));

        // 無障礙／通知讀取跟上次比
        for (Map.Entry<String, String> s : switches(c).entrySet()) {
            boolean on = isOn(c, s.getKey());
            String k = "sw_" + s.getKey();
            if (sp.contains(k) && sp.getBoolean(k, false) != on)
                add.add(new Rec(now, on ? "on" : "off", s.getValue() + (on ? "已打開" : "被關掉了（App 沒在執行的時候發生，最晚在這個時間之前）")));
            e.putBoolean(k, on);
        }
        append(c, add.toArray(new Rec[0]));
        e.commit();
    }

    /** Android 15 以上才查得到。用反射是因為有些 App 用比較舊的 SDK 編譯。 */
    private static String startDetail(Context c) {
        if (Build.VERSION.SDK_INT < 35) return "";
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            Method m = ActivityManager.class.getMethod("getHistoricalProcessStartReasons", int.class);
            List<?> l = (List<?>) m.invoke(am, 1);
            if (l == null || l.isEmpty()) return "";
            Object info = l.get(0);
            Object pid = info.getClass().getMethod("getPid").invoke(info);
            if (!(pid instanceof Integer) || (Integer) pid != android.os.Process.myPid()) return "";
            int reason = (Integer) info.getClass().getMethod("getReason").invoke(info);
            boolean stopped = Boolean.TRUE.equals(info.getClass().getMethod("wasForceStopped").invoke(info));
            String r = startText(reason);
            return (r.isEmpty() ? "" : "（" + r + "）") + (stopped ? "，之前一直停在「強制停止」狀態" : "");
        } catch (Throwable t) { return ""; }
    }

    static String startText(int r) {
        switch (r) {
            case 0: return "定時鬧鐘叫醒";
            case 2: return "開機自動啟動";
            case 3: return "收到系統廣播";
            case 4: return "其他 App 讀取資料";
            case 5: return "系統排程工作";
            case 6: return "手動點開";
            case 7: return "從多工畫面打開";
            case 9: return "收到推播";
            case 10: return "系統啟動背景服務";
            case 11: return "畫面被打開";
            default: return "";
        }
    }

    /** 系統把好幾種情況都記成「使用者要求」，要看說明文字才分得出來。 */
    private static boolean swiped(int r, String d) { return r == 10 && d.contains("remove task"); }
    private static boolean installed(int r, String d) { return r == 10 && (d.contains("installPackage") || d.contains("replace")); }

    static String exitType(int r, String d) {
        if (swiped(r, d)) return "kill";
        if (installed(r, d)) return "exit";
        switch (r) {
            case 10: case 11: return "stop";
            case 4: case 5: case 6: case 7: return "crash";
            case 1: case 8: case 12: case 15: case 16: return "exit";
            default: return "kill";
        }
    }

    static String exitText(int r, int status, String d) {
        if (swiped(r, d)) return "從多工畫面被滑掉或一鍵清理";
        if (installed(r, d)) return "App 更新，舊的程式結束";
        switch (r) {
            case 1: return "App 自己結束";
            case 2: return status == 9 ? "被系統直接結束（SIGKILL）" : "被系統訊號結束（" + status + "）";
            case 3: return "記憶體不足，被系統清掉";
            case 4: return "App 當掉";
            case 5: return "App 當掉（底層程式）";
            case 6: return "App 沒有回應，被系統關掉";
            case 7: return "App 啟動失敗";
            case 8: return "權限變更，系統重啟 App";
            case 9: return "用電或資源過多，被系統關掉";
            case 10: return "被強制停止";
            case 11: return "使用者或分身被停用";
            case 12: return "依賴的程式關閉，跟著被關";
            case 13: return "被系統以其他理由關掉";
            case 14: return "被系統冷凍後關掉";
            case 15: return "App 被停用或元件變更";
            case 16: return "App 更新，舊的程式結束";
            default: return "原因不明";
        }
    }

    // ───────────────────────── 無障礙／通知讀取 ─────────────────────────

    /** 這個 App 有登記的無障礙、通知讀取服務：key＝a|類別 或 n|類別，value＝顯示名稱。 */
    static Map<String, String> switches(Context c) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(),
                    PackageManager.GET_SERVICES | PackageManager.MATCH_DISABLED_COMPONENTS);
            if (p.services == null) return out;
            for (ServiceInfo s : p.services) {
                if ("android.permission.BIND_ACCESSIBILITY_SERVICE".equals(s.permission)) out.put("a|" + s.name, "無障礙");
                else if ("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE".equals(s.permission)) out.put("n|" + s.name, "通知讀取");
            }
        } catch (Throwable ignored) { }
        return out;
    }

    static boolean isOn(Context c, String key) {
        String list = Settings.Secure.getString(c.getContentResolver(),
                key.startsWith("a|") ? Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES : "enabled_notification_listeners");
        return listed(list, c.getPackageName(), key.substring(2));
    }

    static boolean listed(String list, String pkg, String cls) {
        if (list == null) return false;
        for (String s : list.split(":")) {
            ComponentName n = ComponentName.unflattenFromString(s.trim());
            if (n != null && n.getPackageName().equals(pkg) && n.getClassName().equals(cls)) return true;
        }
        return false;
    }

    /** App 還活著的時候，開關一變就記下準確時間。 */
    private static void watchSwitches(Context c) {
        final Map<String, String> sw = switches(c);
        if (sw.isEmpty()) return;
        ContentObserver o = new ContentObserver(worker) {
            @Override public void onChange(boolean self) {
                try {
                    SharedPreferences sp = sp(c);
                    for (Map.Entry<String, String> s : sw.entrySet()) {
                        boolean on = isOn(c, s.getKey());
                        String k = "sw_" + s.getKey();
                        if (sp.getBoolean(k, false) == on) continue;
                        sp.edit().putBoolean(k, on).commit();
                        append(c, new Rec(System.currentTimeMillis(), on ? "on" : "off", s.getValue() + (on ? "已打開" : "被關掉了")));
                    }
                    if (Guard.enabled(c)) worker.postDelayed(() -> { try { Guard.heal(c, false); } catch (Throwable ignored) { } }, 3000);
                } catch (Throwable ignored) { }
            }
        };
        c.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, o);
        c.getContentResolver().registerContentObserver(Settings.Secure.getUriFor("enabled_notification_listeners"), false, o);
    }

    // ───────────────────────── 當掉 ─────────────────────────

    private static void catchCrash(Context c) {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try { append(c, new Rec(System.currentTimeMillis(), "crash", "當掉的位置：" + crashText(e, c.getPackageName()))); } catch (Throwable ignored) { }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    static String crashText(Throwable e, String pkg) {
        Throwable root = e;
        for (int i = 0; i < 10 && root.getCause() != null && root.getCause() != root; i++) root = root.getCause();
        StringBuilder sb = new StringBuilder(root.getClass().getSimpleName());
        String m = redact(root.getMessage());
        if (!m.isEmpty()) sb.append("：").append(cut(clean(m), 120));
        int n = 0;
        for (StackTraceElement s : root.getStackTrace()) {
            if (n >= 5) break;
            sb.append(" ← ").append(s.getClassName().substring(s.getClassName().lastIndexOf('.') + 1)).append('.').append(s.getMethodName()).append(':').append(s.getLineNumber());
            n++;
        }
        return sb.toString();
    }

    /** 把網址後面的參數和看起來像金鑰的長字串遮掉，避免 API Key 進到紀錄裡。 */
    static String redact(String s) {
        if (s == null) return "";
        return s.replaceAll("(https?://[^\\s?]+)\\?\\S*", "$1?…")
                .replaceAll("(?i)(key|token|secret|password|authorization|bearer)([\"'\\s:=]+)[^\\s\"',]{6,}", "$1$2***")
                .replaceAll("\\b(?=[A-Za-z_-]*\\d)(?=[\\d_-]*[A-Za-z])[A-Za-z0-9_-]{30,}\\b", "***");
    }

    static String cut(String s, int n) { return s.length() <= n ? s : s.substring(0, n) + "…"; }

    // ───────────────────────── 長按圖示的捷徑 ─────────────────────────

    private static void addShortcut(Context c) {
        if (Build.VERSION.SDK_INT < 25) return;
        try {
            ShortcutManager sm = c.getSystemService(ShortcutManager.class);
            if (sm == null) return;
            for (ShortcutInfo s : sm.getDynamicShortcuts()) if ("blackbox".equals(s.getId())) return;
            if (sm.getDynamicShortcuts().size() + sm.getManifestShortcuts().size() >= sm.getMaxShortcutCountPerActivity()) return;
            sm.addDynamicShortcuts(Collections.singletonList(new ShortcutInfo.Builder(c, "blackbox")
                    .setShortLabel("黑盒子")
                    .setLongLabel("黑盒子（被關掉的紀錄）")
                    .setIcon(Icon.createWithResource("android", android.R.drawable.ic_menu_recent_history))
                    .setRank(9)
                    .setIntent(new Intent(c, Screen.class).setAction(Intent.ACTION_VIEW))
                    .build()));
        } catch (Throwable ignored) { }
    }

    // ───────────────────────── 總結與文字報告 ─────────────────────────

    /** 用最近 7 天的紀錄講白話結論。 */
    static String summary(List<Rec> all, long now, Map<String, Boolean> switchState) {
        int stop = 0, kill = 0, crash = 0, off = 0; long lastStop = 0, lastOff = 0;
        for (Rec r : all) {
            if (now - r.at > 7L * 86400_000L) continue;
            switch (r.type) {
                case "stop": stop++; lastStop = Math.max(lastStop, r.at); break;
                case "kill": kill++; break;
                case "crash": if (!r.text.startsWith("當掉的位置")) crash++; break;
                case "off": off++; lastOff = Math.max(lastOff, r.at); break;
                default: break;
            }
        }
        StringBuilder sb = new StringBuilder("最近 7 天\n");
        sb.append("・被強制停止 ").append(stop).append(" 次").append(lastStop > 0 ? "（最近 " + time(lastStop) + "）" : "").append('\n');
        sb.append("・被系統清掉 ").append(kill).append(" 次\n");
        sb.append("・當掉或沒回應 ").append(crash).append(" 次\n");
        if (!switchState.isEmpty()) sb.append("・無障礙／通知讀取被關 ").append(off).append(" 次").append(lastOff > 0 ? "（最近 " + time(lastOff) + "）" : "").append('\n');
        sb.append('\n');
        boolean nowOff = switchState.containsValue(false);
        if (stop > 0) sb.append("判斷：有被「強制停止」。可能是手機管家清理，也可能是你自己按的，對一下時間就知道。被強制停止後，鬧鐘和開機啟動都會失效，要先把「自啟動」打開。");
        else if (crash > 0) sb.append("判斷：App 自己有當掉。這是程式的問題，請按「複製紀錄」回報。");
        else if (kill > 0) sb.append("判斷：被系統在背景清掉。請把省電策略改成「無限制」，並在多工畫面鎖住 App。");
        else if (off > 0 || nowOff) sb.append("判斷：App 沒被關，但是無障礙或通知讀取的開關是關的，請重新打開。");
        else sb.append("判斷：目前沒有發現異常關閉。");
        return sb.toString();
    }

    static String time(long t) { return new SimpleDateFormat("MM/dd HH:mm:ss", Locale.TAIWAN).format(new Date(t)); }

    static Map<String, Boolean> switchState(Context c) {
        Map<String, Boolean> m = new LinkedHashMap<>();
        for (Map.Entry<String, String> s : switches(c).entrySet()) m.put(s.getValue() + (m.containsKey(s.getValue()) ? " 2" : ""), isOn(c, s.getKey()));
        return m;
    }

    /** 現在的狀態：會影響背景存活的設定。 */
    static String status(Context c) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Boolean> s : switchState(c).entrySet())
            sb.append("・").append(s.getKey()).append("：").append(s.getValue() ? "開著" : "關著").append('\n');
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            sb.append("・電池最佳化：").append(pm.isIgnoringBatteryOptimizations(c.getPackageName()) ? "已排除（好）" : "沒有排除，背景可能被限制").append('\n');
        } catch (Throwable ignored) { }
        if (Build.VERSION.SDK_INT >= 28) try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am.isBackgroundRestricted()) sb.append("・系統限制背景執行：是（不好，請改成無限制）\n");
            int b = ((UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE)).getAppStandbyBucket();
            sb.append("・系統活躍等級：").append(b <= 10 ? "活躍" : b <= 20 ? "常用" : b <= 30 ? "偶爾用" : b <= 40 ? "很少用" : "受限制").append('\n');
        } catch (Throwable ignored) { }
        sb.append("・自啟動：Android 查不到，請到手機設定裡確認\n");
        return sb.toString().trim();
    }

    static String report(Context c) {
        List<Rec> all = read(c);
        String ver = "?", name = c.getPackageName();
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            ver = p.versionName;
            name = String.valueOf(c.getApplicationInfo().loadLabel(c.getPackageManager()));
        } catch (Throwable ignored) { }
        StringBuilder sb = new StringBuilder("【黑盒子】").append(name).append(' ').append(ver).append('\n');
        sb.append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append("｜Android ").append(Build.VERSION.RELEASE).append("｜").append(Build.DISPLAY).append("\n\n");
        sb.append(summary(all, System.currentTimeMillis(), switchState(c))).append("\n\n現在狀態\n").append(status(c)).append("\n\n紀錄（新的在上面）\n");
        for (int i = all.size() - 1; i >= 0; i--) sb.append(time(all.get(i).at)).append("　").append(all.get(i).text).append('\n');
        return sb.toString();
    }

    // ───────────────────────── 自動啟動 ─────────────────────────

    /** 系統一啟動 App 就會先建立它，所以不用改各 App 的 Application。 */
    public static final class Init extends ContentProvider {
        @Override public boolean onCreate() {
            try {
                Context c = getContext();
                if (c != null) start(c.getApplicationContext() != null ? c.getApplicationContext() : c);
            } catch (Throwable ignored) { }
            return true;
        }
        /** 只有 adb／Shizuku（百寶箱的一鍵設定）和 App 自己可以打開或關掉自動恢復。 */
        @Override public Bundle call(String method, String arg, Bundle extras) {
            int uid = android.os.Binder.getCallingUid();
            if (uid != 2000 && uid != 0 && uid != android.os.Process.myUid()) return null;
            Context c = getContext();
            if (c == null) return null;
            long id = android.os.Binder.clearCallingIdentity();
            try {
                if ("guard_on".equals(method)) Guard.set(c, true);
                else if ("guard_off".equals(method)) Guard.set(c, false);
                Bundle b = new Bundle();
                b.putBoolean("guard", Guard.enabled(c));
                return b;
            } finally { android.os.Binder.restoreCallingIdentity(id); }
        }
        @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
        @Override public String getType(Uri u) { return null; }
        @Override public Uri insert(Uri u, ContentValues v) { return null; }
        @Override public int delete(Uri u, String s, String[] a) { return 0; }
        @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
    }

    // ───────────────────────── 畫面 ─────────────────────────

    public static final class Screen extends Activity {
        private int fg, sub, bg, card;

        @Override protected void onCreate(Bundle b) {
            super.onCreate(b);
            setTitle("黑盒子");
            render();
        }

        @Override protected void onResume() { super.onResume(); render(); }

        private void render() {
            boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            fg = dark ? 0xFFEDEDED : 0xFF1B1B1F; sub = dark ? 0xFFB4B4BC : 0xFF5A5A63;
            bg = dark ? 0xFF121214 : 0xFFF3F3F6; card = dark ? 0xFF1F1F23 : Color.WHITE;
            getWindow().setStatusBarColor(bg);
            getWindow().setNavigationBarColor(bg);
            getWindow().getDecorView().setSystemUiVisibility(dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0));

            final LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            final int m = dp(16);
            root.setPadding(m, m, m, m);

            text(root, "黑盒子", 24, fg, true);
            text(root, "記錄這個 App 什麼時候、為什麼被關掉。紀錄只存在這支手機，不會上傳。", 14, sub, false);

            List<Rec> all = read(this);
            text(box(root), summary(all, System.currentTimeMillis(), switchState(this)), 15, fg, false);

            LinearLayout st = box(root);
            text(st, "現在狀態", 16, fg, true);
            text(st, status(this), 14, fg, false);

            if (Guard.supported(this)) guardCard(root);

            LinearLayout row = new LinearLayout(this);
            row.setPadding(0, dp(12), 0, 0);
            root.addView(row);
            button(row, "複製紀錄", v -> {
                ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("黑盒子", report(this)));
                Toast.makeText(this, "已複製，可以直接貼給 Claude 或貼到回報", Toast.LENGTH_SHORT).show();
            });
            button(row, "分享", v -> {
                try {
                    startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report(this)), "分享紀錄"));
                } catch (Throwable t) { Toast.makeText(this, "沒有可以分享的 App", Toast.LENGTH_SHORT).show(); }
            });
            LinearLayout row2 = new LinearLayout(this);
            root.addView(row2);
            button(row2, "App 設定（電池、權限）", v -> {
                try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
                catch (Throwable t) { Toast.makeText(this, "打不開，請到手機設定裡找這個 App", Toast.LENGTH_SHORT).show(); }
            });
            button(row2, "清除", v -> new AlertDialog.Builder(this).setMessage("要清除這個 App 的黑盒子紀錄嗎？清掉就找不回來了。")
                    .setPositiveButton("清除", (d, w) -> { clear(this); render(); }).setNegativeButton("取消", null).show());

            LinearLayout list = box(root);
            text(list, "紀錄（新的在上面）", 16, fg, true);
            if (all.isEmpty()) text(list, "還沒有紀錄，過幾秒再打開看看。", 14, sub, false);
            for (int i = all.size() - 1; i >= 0; i--) {
                Rec r = all.get(i);
                text(list, time(r.at), 12, sub, false).setPadding(0, dp(10), 0, 0);
                text(list, mark(r.type) + r.text, 14, color(r.type), false).setPadding(0, 0, 0, 0);
            }

            ScrollView sv = new ScrollView(this);
            sv.setBackgroundColor(bg);
            sv.addView(root);
            sv.setOnApplyWindowInsetsListener((v, in) -> {
                v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
                return in;
            });
            setContentView(sv);
        }

        private void guardCard(LinearLayout root) {
            LinearLayout g = box(root);
            boolean on = Guard.enabled(this), ok = Guard.canWrite(this);
            boolean a11y = false;
            for (String k : switches(this).keySet()) a11y |= k.startsWith("a|");
            text(g, "自動恢復：" + (on ? "開著" : "關著"), 16, fg, true);
            text(g, on ? "開機後和大約每 15 分鐘檢查一次，被關掉就自己恢復；被強制停止時，由其他也打開自動恢復的 App 叫醒。\n要真的停用這個 App，請先關掉這個開關，不然它會被叫醒。"
                       : "打開後，App 或無障礙被系統關掉時會自己恢復。需要的項目請先開好再打開這個開關。", 14, sub, false);
            LinearLayout r1 = new LinearLayout(this); g.addView(r1);
            button(r1, on ? "關掉自動恢復" : "打開自動恢復", v -> { Guard.set(this, !on); if (!on) Guard.askNotify(this); render(); });

            text(g, "還要做這幾件事才會有效", 15, fg, true);
            if (a11y) {
                text(g, "① 授權「寫入安全設定」：" + (ok ? "已授權 ✓" : "還沒授權"), 14, ok ? fg : color("off"), false);
                if (!ok) {
                    text(g, "最簡單：裝免Root百寶箱，到「守護中心」按一鍵設定。或用電腦執行下面複製的指令。授權一次就好，重開機不會消失。", 13, sub, false);
                    LinearLayout r2 = new LinearLayout(this); g.addView(r2);
                    Intent hub = getPackageManager().getLaunchIntentForPackage("tw.local.enhancer");
                    if (hub != null && !getPackageName().equals("tw.local.enhancer")) button(r2, "打開百寶箱", v -> startActivity(hub));
                    button(r2, "複製電腦指令", v -> {
                        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("adb",
                                "adb shell pm grant " + getPackageName() + " android.permission.WRITE_SECURE_SETTINGS"));
                        Toast.makeText(this, "已複製", Toast.LENGTH_SHORT).show();
                    });
                }
            }
            text(g, (a11y ? "② " : "① ") + "手機設定裡打開「自啟動」；多工畫面把這個 App 鎖住", 14, fg, false);
            text(g, (a11y ? "③ " : "② ") + "省電改成「無限制／允許後台高耗電」", 14, fg, false);
            LinearLayout r3 = new LinearLayout(this); g.addView(r3);
            button(r3, "開自啟動", v -> Guard.openAutostart(this, getPackageName()));
            button(r3, "省電不限制", v -> Guard.openBattery(this));
        }

        private String mark(String t) {
            switch (t) {
                case "stop": case "kill": return "⛔ ";
                case "crash": return "💥 ";
                case "off": return "⚠️ ";
                case "on": return "✅ ";
                case "boot": return "🔄 ";
                case "start": return "▶ ";
                default: return "・";
            }
        }

        private int color(String t) {
            boolean dark = fg == 0xFFEDEDED;
            switch (t) {
                case "stop": case "kill": case "crash": return dark ? 0xFFFF9A8F : 0xFFB3261E;
                case "off": return dark ? 0xFFFFC46B : 0xFF8A5000;
                default: return fg;
            }
        }

        private LinearLayout box(LinearLayout parent) {
            LinearLayout l = new LinearLayout(this);
            l.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable g = new GradientDrawable();
            g.setColor(card); g.setCornerRadius(dp(14));
            l.setBackground(g);
            l.setPadding(dp(14), dp(12), dp(14), dp(14));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(12);
            parent.addView(l, lp);
            return l;
        }

        private TextView text(LinearLayout parent, String s, int size, int color, boolean bold) {
            TextView t = new TextView(this);
            t.setText(s); t.setTextSize(size); t.setTextColor(color);
            t.setLineSpacing(dp(2), 1f);
            t.setPadding(0, dp(4), 0, 0);
            if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setTextIsSelectable(true);
            parent.addView(t);
            return t;
        }

        private void button(LinearLayout row, String s, View.OnClickListener l) {
            Button b = new Button(this);
            b.setText(s); b.setAllCaps(false); b.setTextSize(15); b.setGravity(Gravity.CENTER);
            b.setOnClickListener(l);
            row.addView(b, new LinearLayout.LayoutParams(0, -2, 1f));
        }

        private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    }
}
