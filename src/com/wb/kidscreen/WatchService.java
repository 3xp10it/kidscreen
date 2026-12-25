package com.wb.kidscreen;

import android.accessibilityservice.AccessibilityService;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 无障碍服务：盯着前台是哪个 app，目标 app 用够时长就把它顶回桌面并锁屏。
 *
 * 关键设计：不依赖"窗口变化事件"来判断前台是谁。
 * 因为对话框、通知栏、锁屏这类临时窗口出现时会打断状态，而它们消失时
 * 系统不会再发一次事件，状态就卡死了。改成每秒主动查一次前台包名，
 * 任何临时窗口消失后都能自动恢复。
 */
public class WatchService extends AccessibilityService {

    private static final String TAG = "Kidscreen";
    private static final String CH_ID = "kidscreen";

    /**
     * v2.1 起是「每日时长」：每个 app 每天最多看它自己的分钟数，当天用完就锁到第二天 0 点，
     * 0 点后自动清零重新计时（不再有「休息一会儿又能再看一轮」）。
     */

    /** 锁定/时段外被踢回时，两次踢回的最小间隔 */
    private static final long KICK_DEBOUNCE_MS = 2500L;

    /**
     * 家长在界面上改了限额，要求把这一轮的计时和冷却都清零。
     * 界面和服务在同一个进程里，用静态标志传递最省事 —— 不需要广播，也不用重启服务。
     * 不清零的话会很难理解：限额从 30 分钟改成 2 分钟，已用的 1 分 15 秒还在，
     * 孩子看 45 秒就被限制了，看起来像「压根没过 2 分钟」。
     *
     * v2.0 起每个 app 单独计时：界面先把 Prefs 里对应 app 的计时/冷却清零，
     * 再调 requestReset()，服务在下一个 tick 重新从 Prefs 读当前 app 的进度。
     */
    private static volatile boolean pendingReset = false;

    public static void requestReset() {
        pendingReset = true;
    }

    /** 语音提示的最小间隔（孩子反复点开时不至于一直念） */
    private static final long SCHEDULE_SPEAK_GAP_MS = 60 * 1000L;

    /** 到点锁屏后临时静音多久再恢复音量（只为了盖住 pause 生效前的声音，不静音一整晚） */
    private static final long MUTE_HOLD_MS = 8 * 1000L;

    private Handler handler;
    private Runnable ticker;

    private Set<String> targets;
    /** 当前前台的目标 app 包名；null = 当前不在任何目标 app 里 */
    private String curPkg;
    private long limitMs;
    private long usedMs;
    /** 当前日期键（yyyyMMdd）：跨过 0 点要把内存里的今日已用重读（自动归零） */
    private String curDay;
    private long lastKickTs;
    private long lastScheduleSpeakTs;
    private int saveCounter;

    private TextToSpeech tts;
    private boolean ttsReady;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Log.i(TAG, "service connected");

        handler = new Handler(Looper.getMainLooper());
        targets = Prefs.targets(this);
        curPkg = null;
        usedMs = 0;
        limitMs = 0;

        // 每日时长按日期键判断：昨天用掉的不会带进今天，不需要额外清理
        long now = System.currentTimeMillis();
        curDay = Prefs.dayKey(now);

        createChannel();
        startTicker();
        initTts();

        // 上次被静音了但已经不在锁定状态（比如中途重启过）→ 把音量还回去
        if (Prefs.isMuted(this) && !Prefs.anyCooldown(this, now)) {
            restoreMedia();
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        // 事件只用来"尽快"感知切换；真正的判断在 tick 里轮询完成
        try {
            long now = System.currentTimeMillis();
            targets = Prefs.targets(this);
            updateForegroundState(now);
            if (curPkg != null
                    && (Prefs.appBlockedUntil(this, curPkg) > now
                    || Prefs.appLimitMs(this, curPkg) <= 0
                    || !Prefs.allowedNow(this, now))) {
                kick();
            }
        } catch (Throwable t) {
            Log.w(TAG, "event handling failed", t);
        }
    }

    private void startTicker() {
        ticker = new Runnable() {
            @Override
            public void run() {
                try {
                    tick();
                } catch (Throwable t) {
                    Log.e(TAG, "tick error", t);
                }
                handler.postDelayed(this, 1000L);
            }
        };
        handler.postDelayed(ticker, 1000L);
    }

    private void tick() {
        long now = System.currentTimeMillis();
        targets = Prefs.targets(this);

        // 跨过 0 点：今日已用自动归零（Prefs.appUsedMs 按日期判断），内存里的 usedMs 也要重读
        String today = Prefs.dayKey(now);
        if (!today.equals(curDay)) {
            curDay = today;
            if (curPkg != null) {
                usedMs = Prefs.appUsedMs(this, curPkg, now);
            }
            Log.i(TAG, "new day: " + today + " used reset");
        }

        // 家长改过设置：界面已经把 Prefs 里对应 app 的计时/锁定清零，这里重新读一遍
        if (pendingReset) {
            pendingReset = false;
            if (curPkg != null) {
                usedMs = Prefs.appUsedMs(this, curPkg, now);
                limitMs = Prefs.appLimitMs(this, curPkg);
            }
            if (Prefs.isMuted(this) && !Prefs.anyCooldown(this, now)) restoreMedia();
            Log.i(TAG, "reload state after settings change");
        }

        // 锁定都到期了（过了 0 点），把音量还回去
        if (Prefs.isMuted(this) && !Prefs.anyCooldown(this, now)) {
            restoreMedia();
        }

        updateForegroundState(now);

        if (curPkg == null) return;

        limitMs = Prefs.appLimitMs(this, curPkg);

        // 今天的时间已用完（锁到 0 点）：直接踢回去
        if (Prefs.appBlockedUntil(this, curPkg) > now) {
            kick();
            return;
        }

        // 熄屏时不计时，也不做时段判断
        if (!isScreenOn()) return;

        // 时长设为 0：完全不让看这个 app，打开就立刻踢回并锁屏（没有冷却期，每次打开都踢）
        if (limitMs <= 0) {
            kick();
            return;
        }

        // 不在允许观看的时段：立刻踢回并锁屏。今日已用不清零 —— 每天的额度是一整天的，
        // 不会因为到了下一个允许时段就重新给一份。
        if (!Prefs.allowedNow(this, now)) {
            kick();
            return;
        }

        // 今天已用满但锁定标记丢了（极端情况兜底）：直接按到点处理
        if (usedMs >= limitMs) {
            trigger();
            return;
        }

        usedMs += 1000L;
        if (usedMs >= limitMs) {
            trigger();
            return;
        }
        if (++saveCounter >= 10) {
            saveCounter = 0;
            Prefs.setAppUsedMs(this, curPkg, usedMs, now);
            Prefs.setAppLastActive(this, curPkg, now);
        }
    }

    /** 轮询当前前台包名，更新 curPkg；切换 app 时把上一个 app 的进度落盘 */
    private void updateForegroundState(long now) {
        String fg = currentForegroundPkg();
        if (fg == null) return;                 // 查不到就维持原状，不轻易翻转
        boolean isTarget = targets != null && targets.contains(fg);

        if (isTarget) {
            if (!fg.equals(curPkg)) {
                if (curPkg != null) {
                    Prefs.setAppUsedMs(this, curPkg, usedMs, now);
                    Prefs.setAppLastActive(this, curPkg, now);
                    Log.i(TAG, "target left (" + fg + "), used=" + usedMs + " for " + curPkg);
                }
                curPkg = fg;
                usedMs = Prefs.appUsedMs(this, fg, now);
                limitMs = Prefs.appLimitMs(this, fg);
                Prefs.setAppLastActive(this, fg, now);
                Log.i(TAG, "target entered: " + fg + " used=" + usedMs + " limit=" + limitMs);
            }
        } else if (curPkg != null) {
            Prefs.setAppUsedMs(this, curPkg, usedMs, now);
            Prefs.setAppLastActive(this, curPkg, now);
            Log.i(TAG, "target left (" + fg + "), used=" + usedMs + " for " + curPkg);
            curPkg = null;
        }
    }

    private String currentForegroundPkg() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return null;
            CharSequence p = root.getPackageName();
            return p == null ? null : p.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 初始化语音合成（用系统默认引擎，这台平板上是讯飞） */
    private void initTts() {
        try {
            tts = new TextToSpeech(getApplicationContext(), new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    if (status != TextToSpeech.SUCCESS || tts == null) {
                        Log.w(TAG, "tts init failed: " + status);
                        return;
                    }
                    int r = tts.setLanguage(Locale.CHINA);
                    ttsReady = (r != TextToSpeech.LANG_MISSING_DATA
                            && r != TextToSpeech.LANG_NOT_SUPPORTED);
                    try {
                        tts.setSpeechRate(0.92f);   // 稍慢一点，听得清
                    } catch (Throwable ignored) {
                    }
                    Prefs.get(WatchService.this).edit()
                            .putBoolean("tts_ready", ttsReady).apply();
                    Log.i(TAG, "tts ready=" + ttsReady + " langResult=" + r);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "tts create failed", t);
        }
    }

    /**
     * 播报语音，说完（或超时）再执行 after。
     * 引擎不可用时直接执行 after，不影响锁屏。
     */
    private void speakPrompt(final Runnable after) {
        speakText(Prefs.prompt(this), after);
    }

    private void speakText(final String text, final Runnable after) {
        final boolean[] finished = {false};
        final Runnable done = new Runnable() {
            @Override
            public void run() {
                if (finished[0]) return;
                finished[0] = true;
                if (after != null) after.run();
            }
        };
        try {
            if (tts != null && ttsReady) {
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        handler.post(done);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        handler.post(done);
                    }
                });
                int r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "rest");
                Prefs.get(this).edit()
                        .putInt("tts_result", r)
                        .putLong("tts_at", System.currentTimeMillis())
                        .apply();
                if (r == TextToSpeech.SUCCESS) {
                    handler.postDelayed(done, 6000L);   // 兜底：回调不来也照常锁屏
                    return;
                }
                Log.w(TAG, "tts.speak returned " + r);
            }
        } catch (Throwable t) {
            Log.w(TAG, "speak failed", t);
        }
        done.run();
    }

    /** 今天的时间用完：停播放 → 退桌面 → 语音提示 → 锁屏，并把这个 app 锁到第二天 0 点 */
    private void trigger() {
        long now = System.currentTimeMillis();
        final String pkg = curPkg;
        Log.i(TAG, "TRIGGER at used=" + usedMs + " limit=" + limitMs + " for " + pkg);

        curPkg = null;

        if (pkg != null) {
            // 今日已用保留在「已满」状态，锁到第二天 0 点；0 点后按日期自动归零
            Prefs.setAppUsedMs(this, pkg, Math.max(usedMs, limitMs), now);
            Prefs.setAppBlockedUntil(this, pkg, Prefs.nextMidnight(now));
        }
        usedMs = 0;
        Prefs.bumpTrigger(this);

        notifyUser("今天的时间用完啦，明天再来吧～");

        // 顺序很重要：
        // 1) 先停播放，避免"听得到声音、看不到画面"让孩子更闹
        pauseTargets(pkg);
        // 2) 立刻退回桌面，让画面消失
        performGlobalAction(GLOBAL_ACTION_HOME);
        // 3) 延迟再杀进程：pause 是异步 Binder 调用，被限制的 app 收到 pause 后
        //    通常要把播放进度写盘；紧接着 kill 会让这次写入来不及落盘，
        //    明天再进来就丢了进度、只能从头播。
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                killTargets(pkg);
            }
        }, 800L);
        // 3) 说一句提示，说完再锁屏（语音不会被锁屏打断）
        speakPrompt(new Runnable() {
            @Override
            public void run() {
                // 锁屏后临时静音几秒（盖住 pause 生效前漏出的声音），随后恢复，
                // 不会因为「锁到 0 点」就把平板静音一整晚、影响家长用别的 app。
                muteMedia();
                lockScreen();
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        restoreMedia();
                    }
                }, MUTE_HOLD_MS);
            }
        });
    }

    /** 今日已用完 / 时长为 0 / 不在允许时段时又打开了目标 app：立刻再踢一次 */
    private void kick() {
        long now = System.currentTimeMillis();
        if (now - lastKickTs < KICK_DEBOUNCE_MS) return;
        lastKickTs = now;

        final String pkg = curPkg;
        long blocked = pkg != null ? Prefs.appBlockedUntil(this, pkg) : 0L;
        boolean outOfWindow = !Prefs.allowedNow(this, now);
        boolean cooldown = blocked > now;
        boolean zeroLimit = pkg != null && Prefs.appLimitMs(this, pkg) <= 0;

        if (cooldown) {
            Log.i(TAG, "kick daily limit reached: " + pkg);
            toast("今天的时间用完啦，明天再来吧");
            if (now - lastScheduleSpeakTs > SCHEDULE_SPEAK_GAP_MS) {
                lastScheduleSpeakTs = now;
                speakText("今天的时间用完啦，明天再来吧", null);
            }
        } else if (zeroLimit) {
            Log.i(TAG, "kick zero limit: " + pkg);
            toast("这个 app 不能看哦");
            if (now - lastScheduleSpeakTs > SCHEDULE_SPEAK_GAP_MS) {
                lastScheduleSpeakTs = now;
                speakText("这个不能看哦", null);
            }
        } else if (outOfWindow) {
            Log.i(TAG, "kick outside allowed window: " + pkg);
            toast("现在不是看动画的时间，" + Slots.nextText(Prefs.slots(this), now));
            if (now - lastScheduleSpeakTs > SCHEDULE_SPEAK_GAP_MS) {
                lastScheduleSpeakTs = now;
                speakText("现在不是看动画的时间", null);
            }
        } else {
            toast("还没到时间哦～");
        }

        pauseTargets(pkg);
        // 不再整段静音：锁定是到 0 点的，静音会把平板静音一整晚、影响家长用别的 app；
        // 停播放 + 退桌面 + 延迟杀进程已经足够让声音停下来。
        performGlobalAction(GLOBAL_ACTION_HOME);
        if (!cooldown) {
            // 和到点限制一样，延迟 800ms 再杀进程，给播放器留出保存进度的时间
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    killTargets(pkg);
                }
            }, 800L);
        }
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                lockScreen();
            }
        }, 600L);
    }

    /** 尽力结束指定 app（null = 所有目标 app）的进程，让它彻底停止播放 */
    private void killTargets(String pkg) {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return;
            if (pkg != null) {
                try {
                    am.killBackgroundProcesses(pkg);
                    Log.i(TAG, "killed background: " + pkg);
                } catch (Throwable ignored) {
                }
                return;
            }
            if (targets == null) return;
            for (String p : targets) {
                try {
                    am.killBackgroundProcesses(p);
                    Log.i(TAG, "killed background: " + p);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "killTargets failed", t);
        }
    }

    /** 暂停指定 app（null = 所有目标 app）的媒体播放（需要"通知使用权"，否则拿不到 MediaController） */
    private void pauseTargets(String pkg) {
        try {
            MediaSessionManager msm =
                    (MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
            if (msm == null) return;
            List<MediaController> list =
                    msm.getActiveSessions(new ComponentName(this, NotifListener.class));
            if (list == null) return;
            for (MediaController c : list) {
                try {
                    String p = c.getPackageName();
                    boolean hit = pkg != null ? pkg.equals(p)
                            : (targets != null && targets.contains(p));
                    if (hit) {
                        c.getTransportControls().pause();
                        Log.i(TAG, "paused media: " + p);
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "pauseTargets failed (通知使用权可能未授权)", t);
        }
    }

    /** 把媒体音量压到 0（记住原值，稍后/冷却结束后恢复） */
    private void muteMedia() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            if (!Prefs.isMuted(this)) {
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                Prefs.setSavedVolume(this, cur);
                Prefs.setMuted(this, true);
                Log.i(TAG, "saved volume=" + cur);
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            Log.i(TAG, "muted music stream");
        } catch (Throwable t) {
            Log.w(TAG, "mute failed", t);
        }
    }

    /** 恢复被我们改过的音量 */
    private void restoreMedia() {
        try {
            if (!Prefs.isMuted(this)) return;
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            int v = Prefs.savedVolume(this);
            if (v < 0) v = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2;
            am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
            Prefs.setMuted(this, false);
            Log.i(TAG, "restored volume=" + v);
        } catch (Throwable t) {
            Log.w(TAG, "restore failed", t);
        }
    }

    private void lockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
            } catch (Throwable t) {
                Log.w(TAG, "lock screen failed", t);
            }
        }
    }

    private boolean isScreenOn() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    CH_ID, "使用提醒", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("到点关闭动画 app 时提醒");
            nm.createNotificationChannel(ch);
        }
    }

    private void notifyUser(String text) {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(this, 0, i, flags);

            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                b = new Notification.Builder(this, CH_ID);
            } else {
                b = new Notification.Builder(this);
            }
            b.setSmallIcon(android.R.drawable.ic_menu_recent_history)
                    .setContentTitle("动画管家")
                    .setContentText(text)
                    .setAutoCancel(true)
                    .setContentIntent(pi);

            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(1, b.build());
        } catch (Throwable t) {
            Log.w(TAG, "notify failed", t);
        }
    }

    private void toast(String s) {
        try {
            Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onInterrupt() {
        // 无障碍被系统中断时无需特殊处理
    }

    @Override
    public void onDestroy() {
        if (handler != null && ticker != null) {
            handler.removeCallbacks(ticker);
        }
        if (curPkg != null) {
            Prefs.setAppUsedMs(this, curPkg, usedMs, System.currentTimeMillis());
        }
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
                tts = null;
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }
}
