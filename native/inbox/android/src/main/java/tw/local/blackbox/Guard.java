package tw.local.blackbox;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 自動恢復與互相守護（要使用者自己打開才會運作，隨時可以關）。
 *
 * - 開機、更新後，以及大約每 15 分鐘檢查一次：原本開著的無障礙被關掉，就重新打開。
 *   需要「寫入安全設定」授權（免 Root，用 Shizuku 或電腦給一次就好）；沒授權就跳通知請使用者自己開。
 * - 互相守護：同一位開發者的 App 若被強制停止，而且它自己也打開了自動恢復，就把它叫醒。
 *   被強制停止的 App 鬧鐘會全部失效，沒辦法自己醒來，只能靠別的 App。
 * - 使用者把開關關掉後，自己不會再恢復，其他 App 也不會再叫醒它。
 *
 * 所有 App 共用同一份，要改請一起改。版本：1
 */
public final class Guard {

    private Guard() {}

    /** Android 會自己把時間往後延最多 75%，所以實際大約 10～18 分鐘一次。 */
    static final long EVERY = 10 * 60_000L;

    /** App 想在每次檢查前先做的事（例：百寶箱先把忘了還原的嚴格模式還原）。 */
    public static volatile Runnable beforeCheck;
    private static final String K_ON = "guard";
    private static final String PERM = "android.permission.WRITE_SECURE_SETTINGS";
    private static final String TICK = "tw.local.blackbox.Guard$Tick";
    private static final String CH = "blackbox_guard";

    /** 會互相守護的 App。 */
    public static final String[] FAMILY = {
            "tw.local.enhancer",       // 免Root百寶箱
            "tw.local.lineai",         // LINE AI 回覆
            "tw.local.timeline",       // 時間軸助手
            "com.steve.linecallrec",   // LINE 錄音助手
            "tw.local.voicectl",       // 語音操控手機
            "tw.local.manga",          // 漫畫翻譯機
            "tw.local.riftscan",       // 激鬥峽谷戰術輔助
    };

    /** 沒有裝這個模組、只由百寶箱幫忙顧無障礙的 App（LINE 錄音 iQOO 版）。 */
    public static final String[] FOREIGN = { "tw.iqoo.linerecorder" };
    private static final String HUB = "tw.local.enhancer";

    // ───────────────────────── 開關 ─────────────────────────

    /** Manifest 有登記 Guard$Tick 才支援。 */
    public static boolean supported(Context c) {
        try {
            c.getPackageManager().getReceiverInfo(new ComponentName(c, Tick.class), PackageManager.MATCH_DISABLED_COMPONENTS);
            return true;
        } catch (Throwable t) { return false; }
    }

    public static boolean enabled(Context c) { return BlackBox.sp(c).getBoolean(K_ON, false) && supported(c); }

    /** 有沒有「寫入安全設定」授權。 */
    public static boolean canWrite(Context c) { return c.checkSelfPermission(PERM) == PackageManager.PERMISSION_GRANTED; }

    public static boolean canWrite(Context c, String pkg) {
        return c.getPackageManager().checkPermission(PERM, pkg) == PackageManager.PERMISSION_GRANTED;
    }

    /** 別的 App 有沒有打開自動恢復（不用叫醒它就查得到）。 */
    public static boolean enabledIn(Context c, String pkg) {
        try {
            return c.getPackageManager().getComponentEnabledSetting(new ComponentName(pkg, TICK)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Throwable t) { return false; }
    }

    /** 那支 App 的版本有沒有裝這個模組。 */
    public static boolean moduleIn(Context c, String pkg) {
        try {
            c.getPackageManager().getReceiverInfo(new ComponentName(pkg, TICK), PackageManager.MATCH_DISABLED_COMPONENTS);
            return true;
        } catch (Throwable t) { return false; }
    }

    public static boolean isStopped(Context c, String pkg) {
        try { return (c.getPackageManager().getApplicationInfo(pkg, 0).flags & ApplicationInfo.FLAG_STOPPED) != 0; }
        catch (Throwable t) { return false; }
    }

    public static void set(Context c0, boolean on) {
        final Context c = c0.getApplicationContext() != null ? c0.getApplicationContext() : c0;
        if (!supported(c) || BlackBox.sp(c).getBoolean(K_ON, false) == on) return;
        SharedPreferences.Editor e = BlackBox.sp(c).edit().putBoolean(K_ON, on);
        // 只守護現在開著的項目，使用者本來就沒開的不要自作主張
        for (String k : BlackBox.switches(c).keySet()) e.putBoolean("want_" + k, on && BlackBox.isOn(c, k));
        e.commit();
        // 用元件的啟用狀態當記號：其他 App 看得到，沒開的時候也完全不會被開機叫起來
        c.getPackageManager().setComponentEnabledSetting(new ComponentName(c, Tick.class),
                on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP);
        BlackBox.note(c, on ? "打開自動恢復" : "關掉自動恢復");
        schedule(c);
    }

    // ───────────────────────── 暫停（百寶箱的嚴格模式、一鍵隱身） ─────────────────────────

    /** 只是一個記號，不會收任何廣播：百寶箱把它設成啟用＝大家先暫停恢復。 */
    public static final class Pause extends BroadcastReceiver { @Override public void onReceive(Context c, Intent i) { } }

    /** 百寶箱故意關掉無障礙的期間要暫停，不然大家會馬上把它打開，嚴格模式就沒用了。 */
    public static void pause(Context c, boolean on) {
        try {
            c.getPackageManager().setComponentEnabledSetting(new ComponentName(c, Pause.class),
                    on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP);
        } catch (Throwable ignored) { }
    }

    static boolean paused(Context c) {
        try {
            return c.getPackageManager().getComponentEnabledSetting(new ComponentName(HUB, "tw.local.blackbox.Guard$Pause")) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        } catch (Throwable t) { return false; }
    }

    // ───────────────────────── 排程 ─────────────────────────

    private static PendingIntent pi(Context c, int flags) {
        return PendingIntent.getBroadcast(c, 77001, new Intent(c, Tick.class), flags | PendingIntent.FLAG_IMMUTABLE);
    }

    static void schedule(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        PendingIntent p = pi(c, PendingIntent.FLAG_UPDATE_CURRENT);
        if (!enabled(c)) { am.cancel(p); return; }
        // AndAllowWhileIdle：手機放著整晚沒動（深度休眠）也會響
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + EVERY, p);
    }

    /** App 程式一啟動就會呼叫（不管是被什麼叫起來的）。 */
    static void onProcessStart(Context c) {
        if (!enabled(c)) return;
        if (pi(c, PendingIntent.FLAG_NO_CREATE) == null || BlackBox.sp(c).getLong("tick", 0) < System.currentTimeMillis() - 2 * EVERY) schedule(c);
        heal(c, false);
    }

    /** 開機、更新、大約每 15 分鐘。 */
    public static final class Tick extends BroadcastReceiver {
        @Override public void onReceive(Context c0, Intent i) {
            final Context c = c0.getApplicationContext();
            final PendingResult r = goAsync();
            BlackBox.post(() -> {
                try {
                    if (!enabled(c)) return;
                    BlackBox.sp(c).edit().putLong("tick", System.currentTimeMillis()).apply();
                    schedule(c);      // 先排好下一次，後面就算出錯也不會斷掉
                    Runnable b = beforeCheck;
                    if (b != null) try { b.run(); } catch (Throwable ignored) { }
                    heal(c, true);
                    family(c);
                } finally { r.finish(); }
            });
        }
    }

    // ───────────────────────── 顧自己 ─────────────────────────

    static void heal(Context c, boolean deep) {
        if (!enabled(c) || paused(c)) return;
        SharedPreferences sp = BlackBox.sp(c);
        for (Map.Entry<String, String> s : BlackBox.switches(c).entrySet()) {
            String k = s.getKey(), cls = k.substring(2);
            boolean a11y = k.startsWith("a|");
            if (BlackBox.isOn(c, k)) {
                sp.edit().putBoolean("want_" + k, true).remove("told_" + k).apply();
                if (a11y && deep) unstick(c, k, cls);
                continue;
            }
            if (!sp.getBoolean("want_" + k, false)) continue;
            if (a11y && canWrite(c)) {
                if (!budget(sp)) continue;
                sp.edit().remove("stuckAt_" + k).apply();
                if (writeA11y(c, new ComponentName(c.getPackageName(), cls), true)) BlackBox.note(c, "自動恢復：無障礙被關，已重新打開");
            } else tell(c, k, s.getValue(), a11y);
        }
    }

    /** 清單裡有、但系統沒有真的連上（設定頁顯示「無法運作」）：超過 8 分鐘還是這樣，就關掉再開。剛恢復時本來就要幾秒才連得上，不算。 */
    private static void unstick(Context c, String k, String cls) {
        SharedPreferences sp = BlackBox.sp(c);
        boolean bound = false;
        AccessibilityManager am = (AccessibilityManager) c.getSystemService(Context.ACCESSIBILITY_SERVICE);
        for (AccessibilityServiceInfo x : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            ServiceInfo si = x.getResolveInfo() == null ? null : x.getResolveInfo().serviceInfo;
            if (si != null && si.packageName.equals(c.getPackageName()) && si.name.equals(cls)) { bound = true; break; }
        }
        long now = System.currentTimeMillis(), since = sp.getLong("stuckAt_" + k, 0);
        if (bound) { if (since != 0) sp.edit().remove("stuckAt_" + k).apply(); return; }
        if (since == 0 || since > now) { sp.edit().putLong("stuckAt_" + k, now).apply(); return; }
        if (now - since < 8 * 60_000L || !canWrite(c) || !budget(sp)) return;
        ComponentName id = new ComponentName(c.getPackageName(), cls);
        writeA11y(c, id, false);
        SystemClock.sleep(800);
        writeA11y(c, id, true);
        sp.edit().remove("stuckAt_" + k).apply();
        BlackBox.note(c, "自動恢復：無障礙卡住沒連上，已重新連線");
    }

    /** 一小時最多修 10 次，避免跟手機系統一直互相開關。 */
    private static boolean budget(SharedPreferences sp) {
        long hour = System.currentTimeMillis() / 3600_000L;
        int n = sp.getLong("healHour", 0) == hour ? sp.getInt("healN", 0) : 0;
        if (n >= 10) return false;
        sp.edit().putLong("healHour", hour).putInt("healN", n + 1).apply();
        return true;
    }

    /** 加入或移出無障礙清單，其他 App 的無障礙保持原樣。 */
    static boolean writeA11y(Context c, ComponentName id, boolean add) {
        try {
            ContentResolver r = c.getContentResolver();
            String next = editList(Settings.Secure.getString(r, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), id.getPackageName(), id.getClassName(), add);
            Settings.Secure.putString(r, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
            if (!next.isEmpty()) Settings.Secure.putInt(r, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            return true;
        } catch (Throwable t) { return false; }
    }

    static String editList(String list, String pkg, String cls, boolean add) {
        List<String> out = new ArrayList<>();
        if (list != null) for (String s : list.split(":")) {
            s = s.trim();
            if (s.isEmpty() || s.equals("null") || BlackBox.listed(s, pkg, cls)) continue;
            out.add(s);
        }
        if (add) out.add(pkg + "/" + cls);
        return String.join(":", out);
    }

    /** 沒辦法自動打開時，跳通知請使用者按一下。同一次被關只提醒一次。 */
    private static void tell(Context c, String k, String name, boolean a11y) {
        SharedPreferences sp = BlackBox.sp(c);
        if (sp.getBoolean("told_" + k, false)) return;
        sp.edit().putBoolean("told_" + k, true).apply();
        BlackBox.note(c, name + "被關，沒辦法自動打開" + (a11y ? "（還沒授權「寫入安全設定」）" : "") + "，已通知你");
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel(CH, "自動恢復提醒", NotificationManager.IMPORTANCE_HIGH));
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH) : new Notification.Builder(c);
            Intent i = new Intent(a11y ? Settings.ACTION_ACCESSIBILITY_SETTINGS : "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            CharSequence app = c.getApplicationInfo().loadLabel(c.getPackageManager());
            nm.notify(77002, b.setSmallIcon(android.R.drawable.stat_sys_warning).setContentTitle(app + "停止運作了")
                    .setContentText(name + "被系統關掉，點這裡重新打開").setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(c, 77002, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build());
        } catch (Throwable ignored) { }
    }

    /** 沒辦法自動恢復時要靠通知提醒，所以打開開關時順便要通知權限。 */
    static void askNotify(android.app.Activity a) {
        if (Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            try { a.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 77); } catch (Throwable ignored) { }
    }

    /** 通知讀取有授權、卻沒有連上時用：把元件關掉再開，系統就會重新連線。由各 App 自己判斷何時需要。 */
    public static void rebindListener(Context c, Class<?> cls) {
        SharedPreferences sp = BlackBox.sp(c);
        long now = System.currentTimeMillis();
        if (now - sp.getLong("rebind", 0) < 5 * 60_000L) return;
        sp.edit().putLong("rebind", now).apply();
        PackageManager pm = c.getPackageManager();
        ComponentName n = new ComponentName(c, cls);
        pm.setComponentEnabledSetting(n, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        pm.setComponentEnabledSetting(n, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
        BlackBox.note(c, "自動恢復：通知讀取斷線，已重新連線");
    }

    // ───────────────────────── 顧別人 ─────────────────────────

    static void family(Context c) {
        for (String pkg : FAMILY) if (!pkg.equals(c.getPackageName()) && enabledIn(c, pkg)) help(c, pkg, true);
        if (HUB.equals(c.getPackageName())) for (String pkg : FOREIGN) help(c, pkg, false);
    }

    private static void help(Context c, String pkg, boolean hasModule) {
        PackageManager pm = c.getPackageManager();
        boolean pause = paused(c);
        SharedPreferences sp = BlackBox.sp(c);
        PackageInfo p;
        try { p = pm.getPackageInfo(pkg, PackageManager.GET_SERVICES); } catch (Throwable t) { return; }
        String name = String.valueOf(p.applicationInfo.loadLabel(pm));
        boolean stopped = isStopped(c, pkg);
        // 無障礙：之前看過它開著、現在不見了，就放回去。系統要連上它的無障礙，也會順便把它叫醒
        String list = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean put = false;
        if (p.services != null) for (ServiceInfo s : p.services) {
            if (!"android.permission.BIND_ACCESSIBILITY_SERVICE".equals(s.permission)) continue;
            String k = "seen_" + pkg + "/" + s.name;
            if (BlackBox.listed(list, pkg, s.name)) sp.edit().putBoolean(k, true).apply();
            else if (!pause && sp.getBoolean(k, false) && canWrite(c) && budget(sp)) put |= writeA11y(c, new ComponentName(pkg, s.name), true);
        }
        if (stopped && hasModule) wake(c, pkg);
        if (put || stopped) {
            SystemClock.sleep(2500);
            boolean up = !isStopped(c, pkg);
            if (stopped) BlackBox.note(c, "互相守護：" + name + " 被強制停止，" + (up ? "已叫醒" : "叫不醒（可能被手機擋住，請檢查自啟動）"));
            else BlackBox.note(c, "互相守護：" + name + " 的無障礙被關，已重新打開");
        }
    }

    /** 碰一下它的 BlackBox$Init，系統就會把它的程式啟動起來。 */
    static void wake(Context c, String pkg) {
        ContentProviderClient x = null;
        try { x = c.getContentResolver().acquireUnstableContentProviderClient(Uri.parse("content://" + pkg + ".blackbox")); }
        catch (Throwable ignored) { }
        finally { if (x != null) x.close(); }
    }

    // ───────────────────────── 打開手機設定頁 ─────────────────────────

    /** 各廠牌的「自啟動」頁，打不開就到 App 資訊頁。 */
    public static void openAutostart(Context c, String pkg) {
        String[][] pages = {
                {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"},
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.oplus.safecenter", "com.oplus.safecenter.startupapp.view.StartupAppListActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
        };
        for (String[] x : pages) try {
            c.startActivity(new Intent().setClassName(x[0], x[1]).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        } catch (Throwable ignored) { }
        openDetails(c, pkg);
    }

    public static void openDetails(Context c, String pkg) {
        try { c.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Throwable ignored) { }
    }

    static void openBattery(Context c) {
        try { c.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + c.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Throwable t) { openDetails(c, c.getPackageName()); }
    }
}
