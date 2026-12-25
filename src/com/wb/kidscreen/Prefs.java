package com.wb.kidscreen;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 所有配置和运行状态都放在一个 SharedPreferences 里，服务和界面共用。 */
public class Prefs {

    private static final String NAME = "kidscreen";

    public static final String KEY_TARGETS = "targets";
    public static final String KEY_LIMIT_MIN = "limit_min";
    public static final String KEY_USED_MS = "used_ms";
    public static final String KEY_BLOCKED_UNTIL = "blocked_until";
    public static final String KEY_LAST_ACTIVE = "last_active";
    public static final String KEY_TRIGGER_COUNT = "trigger_count";
    public static final String KEY_LAST_TRIGGER = "last_trigger";
    public static final String KEY_MUTED = "muted";
    public static final String KEY_SAVED_VOLUME = "saved_volume";
    public static final String KEY_PROMPT = "prompt";
    public static final String KEY_LOCK_TIP = "lock_tip_done";
    public static final String KEY_SLOTS = "allow_slots";

    // v2.0 起每个 app 单独计时：按包名存各自的限额 / 今日已用 / 锁到何时 / 最近活跃
    public static final String KEY_APP_LIMIT_PREFIX = "limit_min_";
    public static final String KEY_APP_USED_PREFIX = "used_ms_";
    public static final String KEY_APP_DAY_PREFIX = "used_day_";
    public static final String KEY_APP_BLOCKED_PREFIX = "blocked_until_";
    public static final String KEY_APP_LAST_ACTIVE_PREFIX = "last_active_";

    public static final String DEFAULT_PROMPT = "宝宝，要休息了";

    public static final int DEFAULT_LIMIT_MIN = 30;

    public static SharedPreferences get(Context c) {
        return c.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static Set<String> targets(Context c) {
        Set<String> s = get(c).getStringSet(KEY_TARGETS, null);
        return s == null ? new HashSet<String>() : new HashSet<String>(s);
    }

    public static void setTargets(Context c, Set<String> v) {
        get(c).edit().putStringSet(KEY_TARGETS, new HashSet<String>(v)).apply();
    }

    /** 默认时长（分钟）：没有单独设置的 app 都用它 */
    public static int limitMin(Context c) {
        return get(c).getInt(KEY_LIMIT_MIN, DEFAULT_LIMIT_MIN);
    }

    public static long limitMs(Context c) {
        return limitMin(c) * 60L * 1000L;
    }

    /** 该 app 是否单独设置过时长 */
    public static boolean hasAppLimit(Context c, String pkg) {
        return get(c).contains(KEY_APP_LIMIT_PREFIX + pkg);
    }

    /**
     * 该 app 的观看时长（分钟）；没单独设置就回落到默认时长。
     * 允许为 0：表示完全不让看这个 app（打开就退回桌面并锁屏）。
     */
    public static int appLimitMin(Context c, String pkg) {
        int v = get(c).getInt(KEY_APP_LIMIT_PREFIX + pkg, -1);
        return v >= 0 ? v : limitMin(c);
    }

    public static long appLimitMs(Context c, String pkg) {
        return appLimitMin(c, pkg) * 60L * 1000L;
    }

    public static void setAppLimitMin(Context c, String pkg, int min) {
        get(c).edit().putInt(KEY_APP_LIMIT_PREFIX + pkg, min).apply();
    }

    public static void clearAppLimit(Context c, String pkg) {
        get(c).edit().remove(KEY_APP_LIMIT_PREFIX + pkg).apply();
    }

    /** 日期键：本地时间的 yyyyMMdd，用来判断「今日已用」是不是今天的 */
    public static String dayKey(long ms) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ms);
        return String.format(java.util.Locale.US, "%04d%02d%02d",
                c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1,
                c.get(java.util.Calendar.DAY_OF_MONTH));
    }

    /** 下一个本地 0 点（每天时长用完后锁到这一刻） */
    public static long nextMidnight(long ms) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ms);
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        c.add(java.util.Calendar.DAY_OF_MONTH, 1);
        return c.getTimeInMillis();
    }

    /**
     * 该 app 今天已经看了多久。跨天自动归零（旧日期的记录不读出来）。
     * v2.0 的记录没有日期键：升级上来时按「今天」算，避免当天已看的时间被清零。
     */
    public static long appUsedMs(Context c, String pkg, long nowMs) {
        SharedPreferences sp = get(c);
        long used = sp.getLong(KEY_APP_USED_PREFIX + pkg, 0L);
        if (used <= 0) return 0L;
        String today = dayKey(nowMs);
        String day = sp.getString(KEY_APP_DAY_PREFIX + pkg, "");
        if (today.equals(day)) return used;
        if (day.isEmpty()) {
            sp.edit().putString(KEY_APP_DAY_PREFIX + pkg, today).apply();
            return used;
        }
        return 0L;
    }

    public static void setAppUsedMs(Context c, String pkg, long v, long nowMs) {
        get(c).edit()
                .putLong(KEY_APP_USED_PREFIX + pkg, Math.max(0L, v))
                .putString(KEY_APP_DAY_PREFIX + pkg, dayKey(nowMs))
                .apply();
    }

    public static long appBlockedUntil(Context c, String pkg) {
        return get(c).getLong(KEY_APP_BLOCKED_PREFIX + pkg, 0L);
    }

    public static void setAppBlockedUntil(Context c, String pkg, long v) {
        get(c).edit().putLong(KEY_APP_BLOCKED_PREFIX + pkg, v).apply();
    }

    public static long appLastActive(Context c, String pkg) {
        return get(c).getLong(KEY_APP_LAST_ACTIVE_PREFIX + pkg, 0L);
    }

    public static void setAppLastActive(Context c, String pkg, long v) {
        get(c).edit().putLong(KEY_APP_LAST_ACTIVE_PREFIX + pkg, v).apply();
    }

    /** 清零某个 app 今天的已用时间与锁定（家长改时长 / 手动清零时用） */
    public static void resetAppState(Context c, String pkg) {
        get(c).edit()
                .putLong(KEY_APP_USED_PREFIX + pkg, 0L)
                .remove(KEY_APP_DAY_PREFIX + pkg)
                .putLong(KEY_APP_BLOCKED_PREFIX + pkg, 0L)
                .apply();
    }

    /** 清零所有 app 今天的已用时间与锁定（v1.9 之前的全局旧键一并清掉） */
    public static void resetAllAppState(Context c) {
        SharedPreferences sp = get(c);
        SharedPreferences.Editor e = sp.edit();
        for (String k : new HashSet<String>(sp.getAll().keySet())) {
            if (k.startsWith(KEY_APP_USED_PREFIX) || k.startsWith(KEY_APP_BLOCKED_PREFIX)
                    || k.startsWith(KEY_APP_DAY_PREFIX) || k.startsWith(KEY_APP_LAST_ACTIVE_PREFIX)) {
                e.remove(k);
            }
        }
        e.remove(KEY_USED_MS);
        e.remove(KEY_BLOCKED_UNTIL);
        e.apply();
    }

    /** 是否还有任何一个 app 处于「今天用完」锁定状态（用于决定什么时候恢复音量） */
    public static boolean anyCooldown(Context c, long nowMs) {
        for (String p : targets(c)) {
            if (appBlockedUntil(c, p) > nowMs) return true;
        }
        return false;
    }

    public static int triggerCount(Context c) {
        return get(c).getInt(KEY_TRIGGER_COUNT, 0);
    }

    public static void bumpTrigger(Context c) {
        get(c).edit()
                .putInt(KEY_TRIGGER_COUNT, triggerCount(c) + 1)
                .putLong(KEY_LAST_TRIGGER, System.currentTimeMillis())
                .apply();
    }

    public static String lastTriggerText(Context c) {
        long t = get(c).getLong(KEY_LAST_TRIGGER, 0L);
        if (t <= 0) return "还没有触发过";
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm:ss");
        return f.format(new java.util.Date(t));
    }

    /** 是否被我们静音过（用于恢复） */
    public static boolean isMuted(Context c) {
        return get(c).getBoolean(KEY_MUTED, false);
    }

    public static void setMuted(Context c, boolean v) {
        get(c).edit().putBoolean(KEY_MUTED, v).apply();
    }

    public static int savedVolume(Context c) {
        return get(c).getInt(KEY_SAVED_VOLUME, -1);
    }

    public static void setSavedVolume(Context c, int v) {
        get(c).edit().putInt(KEY_SAVED_VOLUME, v).apply();
    }

    /** 到点播放的语音内容 */
    public static String prompt(Context c) {
        String s = get(c).getString(KEY_PROMPT, null);
        if (s == null || s.trim().isEmpty()) return DEFAULT_PROMPT;
        return s.trim();
    }

    public static void setPrompt(Context c, String v) {
        get(c).edit().putString(KEY_PROMPT, v == null ? "" : v.trim()).apply();
    }

    /**
     * 用户是否已确认「最近任务卡片已锁定」。
     * 系统没有 API 能查到卡片锁没锁，只能让用户自己确认一次，之后不再唠叨。
     */
    public static boolean lockTipDone(Context c) {
        return get(c).getBoolean(KEY_LOCK_TIP, false);
    }

    public static void setLockTipDone(Context c, boolean v) {
        get(c).edit().putBoolean(KEY_LOCK_TIP, v).apply();
    }

    /**
     * 只允许观看的时段：每天生效的若干 "HH:mm-HH:mm"，逗号分隔；空串 = 不限制。
     * 例："18:00-19:00,20:00-21:30"。
     */
    public static String slotsRaw(Context c) {
        String s = get(c).getString(KEY_SLOTS, "");
        return s == null ? "" : s.trim();
    }

    public static void setSlotsRaw(Context c, String v) {
        get(c).edit().putString(KEY_SLOTS, v == null ? "" : v.trim()).apply();
    }

    public static List<Slots.Slot> slots(Context c) {
        return Slots.parseAll(slotsRaw(c));
    }

    /** 当前时刻是否允许观看；没配置时段时永远允许 */
    public static boolean allowedNow(Context c, long nowMs) {
        List<Slots.Slot> s = slots(c);
        return s.isEmpty() || Slots.contains(s, Slots.minuteOfDay(nowMs));
    }
}
