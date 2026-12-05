package tw.local.aircon.inbox;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 接收「LINE AI 回覆」轉過來、看起來像報修的 LINE 訊息，先存在手機裡，
 * 等冷氣師傅助手打開時由 InboxPlugin.lineMessages 讀出來整理。
 * Intent：action = tw.local.aircon.LINE_MSG，extras：sender、text、time（毫秒）。
 */
public class LineMsgReceiver extends BroadcastReceiver {
    static final String ACTION = "tw.local.aircon.LINE_MSG";
    private static final int MAX = 300;

    private static SharedPreferences sp(Context c) { return c.getSharedPreferences("aircon_line_inbox", Context.MODE_PRIVATE); }

    static JSONArray load(Context c) {
        try { return new JSONArray(sp(c).getString("list", "[]")); } catch (Exception e) { return new JSONArray(); }
    }

    @Override
    public void onReceive(Context ctx, Intent it) {
        if (it == null || !ACTION.equals(it.getAction())) return;
        String sender = it.getStringExtra("sender"), text = it.getStringExtra("text");
        long time = it.getLongExtra("time", System.currentTimeMillis());
        if (text == null || text.trim().isEmpty()) return;
        if (text.length() > 4000) text = text.substring(0, 4000);
        try {
            JSONArray old = load(ctx), out = new JSONArray();
            out.put(new JSONObject().put("id", time + "-" + Math.abs((sender + text).hashCode()))
                .put("sender", sender == null ? "" : sender).put("text", text).put("time", time));
            for (int i = 0; i < old.length() && out.length() < MAX; i++) out.put(old.get(i));
            sp(ctx).edit().putString("list", out.toString()).apply();
        } catch (Exception ignored) { }
    }
}
