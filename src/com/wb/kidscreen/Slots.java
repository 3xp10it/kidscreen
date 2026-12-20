package com.wb.kidscreen;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 「允许观看的时段」：每天生效的若干 [start, end) 区间，支持跨夜（如 22:00-07:00）。
 * 纯 Java 工具类，不依赖 Android，方便单独验证解析和判断逻辑。
 */
public class Slots {

    public static class Slot {
        /** 当天分钟数 0..1439 */
        public final int start;
        public final int end;

        public Slot(int start, int end) {
            this.start = start;
            this.end = end;
        }

        /** 跨夜：比如 22:00-07:00，表示 22:00 到第二天 07:00 */
        public boolean overnight() {
            return start > end;
        }
    }

    private Slots() {
    }

    public static String fmt(int minute) {
        return String.format(Locale.US, "%02d:%02d", minute / 60, minute % 60);
    }

    /** 单个时段显示用：18:00-19:00 / 22:00-07:00（次日） */
    public static String label(Slot s) {
        return fmt(s.start) + "-" + fmt(s.end) + (s.overnight() ? "（次日）" : "");
    }

    public static String labels(List<Slot> slots) {
        StringBuilder sb = new StringBuilder();
        for (Slot s : slots) {
            if (sb.length() > 0) sb.append("、");
            sb.append(label(s));
        }
        return sb.toString();
    }

    /** 解析单个时段，如 "18:00-19:00"、"9:00~11:30"、"2200-0700"；失败返回 null */
    public static Slot parse(String text) {
        if (text == null) return null;
        String t = text.trim()
                .replace('：', ':')
                .replace('－', '-')
                .replace('—', '-')
                .replace('–', '-')
                .replace('~', '-')
                .replace('～', '-')
                .replace('到', '-')
                .replace('至', '-')
                .replace(" ", "");
        String[] parts = t.split("-+");
        if (parts.length != 2) return null;
        int a = parseHM(parts[0]);
        int b = parseHM(parts[1]);
        if (a < 0 || b < 0 || a == b) return null;
        return new Slot(a, b);
    }

    private static int parseHM(String s) {
        if (s == null || s.isEmpty()) return -1;
        String[] p = s.split(":");
        int h;
        int m;
        try {
            if (p.length == 2) {
                if (p[0].isEmpty() || p[1].isEmpty()) return -1;
                h = Integer.parseInt(p[0]);
                m = Integer.parseInt(p[1]);
            } else if (p.length == 1 && s.length() == 4) {
                h = Integer.parseInt(s.substring(0, 2));
                m = Integer.parseInt(s.substring(2));
            } else {
                return -1;
            }
        } catch (Throwable t) {
            return -1;
        }
        if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
        return h * 60 + m;
    }

    /** 解析存储的整串 "HH:mm-HH:mm,HH:mm-HH:mm"（空 / 非法项忽略），去重并按开始时间排序 */
    public static List<Slot> parseAll(String raw) {
        List<Slot> out = new ArrayList<Slot>();
        if (raw == null) return out;
        String[] parts = raw.split("[,;，；\\s]+");
        for (String p : parts) {
            Slot s = parse(p);
            if (s == null) continue;
            if (indexOfSame(out, s) < 0) out.add(s);
        }
        sort(out);
        return out;
    }

    public static String join(List<Slot> slots) {
        StringBuilder sb = new StringBuilder();
        for (Slot s : slots) {
            if (sb.length() > 0) sb.append(',');
            sb.append(fmt(s.start)).append('-').append(fmt(s.end));
        }
        return sb.toString();
    }

    public static void sort(List<Slot> slots) {
        Collections.sort(slots, new Comparator<Slot>() {
            @Override
            public int compare(Slot a, Slot b) {
                if (a.start != b.start) return a.start - b.start;
                return a.end - b.end;
            }
        });
    }

    public static int indexOfSame(List<Slot> slots, Slot s) {
        for (int i = 0; i < slots.size(); i++) {
            Slot x = slots.get(i);
            if (x.start == s.start && x.end == s.end) return i;
        }
        return -1;
    }

    /** 某一时刻（当天分钟数）是否落在任一允许时段内 */
    public static boolean contains(List<Slot> slots, int minuteOfDay) {
        for (Slot s : slots) {
            if (s.overnight()) {
                if (minuteOfDay >= s.start || minuteOfDay < s.end) return true;
            } else {
                if (minuteOfDay >= s.start && minuteOfDay < s.end) return true;
            }
        }
        return false;
    }

    public static int minuteOfDay(long ms) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ms);
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
    }

    /** 状态区用：当前是否在允许时段，如 "允许中（到 19:00 结束）" / "不在时段内（18:00 开始）" */
    public static String nowText(List<Slot> slots, long nowMs) {
        if (slots.isEmpty()) return "不限制（全天可看）";
        int now = minuteOfDay(nowMs);
        for (Slot s : slots) {
            boolean in = s.overnight()
                    ? (now >= s.start || now < s.end)
                    : (now >= s.start && now < s.end);
            if (in) {
                return "允许中（到 " + fmt(s.end) + " 结束）";
            }
        }
        Slot best = null;
        int bestD = 0;
        for (Slot s : slots) {
            int d = s.start - now;
            if (d <= 0) d += 1440;
            if (best == null || d < bestD) {
                best = s;
                bestD = d;
            }
        }
        if (best == null) return "不在时段内";
        return "不在时段内（" + (best.start <= now ? "明天 " : "") + fmt(best.start) + " 开始）";
    }

    /** 被时段挡住时给孩子的提示：下一次什么时候能看 */
    public static String nextText(List<Slot> slots, long nowMs) {
        if (slots.isEmpty()) return "";
        int now = minuteOfDay(nowMs);
        Slot best = null;
        int bestD = 0;
        for (Slot s : slots) {
            int d = s.start - now;
            if (d <= 0) d += 1440;
            if (best == null || d < bestD) {
                best = s;
                bestD = d;
            }
        }
        if (best == null) return "";
        return "下一次：" + (best.start <= now ? "明天 " : "今天 ") + fmt(best.start);
    }
}
