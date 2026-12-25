package com.wb.kidscreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.app.TimePickerDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.TimePicker;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {

    private TextView statusView;
    private LinearLayout fixPanel;      // 无障碍没在运行时的修复卡片
    private TextView fixText;
    private LinearLayout lockPanel;     // 「锁定最近任务卡片」提醒
    private LinearLayout appBox;        // 已选 app 及各自时长列表
    private EditText minutesView;
    private EditText promptView;
    private LinearLayout slotBox;       // 已添加的允许时段列表
    private LinearLayout root;
    private TextToSpeech previewTts;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        // 打开 app 就把自检看门狗挂上，不用等下次开机
        BootReceiver.ensureWatchdog(getApplicationContext());

        addTitle("动画管家");
        addHint("每个被限制的 app 每天用满自己的时长，就自动退回桌面并锁屏（第二天 0 点重新计时）。设置了允许时段后，时段外打开会立刻被锁屏。");

        statusView = addText("");
        statusView.setTextSize(14);

        // 无障碍没跑起来时的修复卡片：把「为什么」和「点哪里」写清楚。
        // 只写「点第①步」没用 —— Android 13 起侧载/重装的 app 会先被「受限设置」拦住，
        // 用户在无障碍里勾了也起不来，得先去应用详情里允许受限设置。
        fixPanel = new LinearLayout(this);
        fixPanel.setOrientation(LinearLayout.VERTICAL);
        fixPanel.setBackgroundColor(0x1AFF5722);
        int fp = dp(12);
        fixPanel.setPadding(fp, fp, fp, fp);
        fixPanel.setVisibility(View.GONE);
        fixText = new TextView(this);
        fixText.setTextSize(13);
        fixPanel.addView(fixText);
        fixPanel.addView(makeButton("允许受限设置（进应用详情）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAppDetails();
            }
        }));
        fixPanel.addView(makeButton("打开无障碍设置", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Throwable t) {
                    toast("请手动进入：设置 → 无障碍");
                }
            }
        }));
        root.addView(fixPanel);

        // 「锁定最近任务卡片」提醒 —— 这是唯一能让计时长期稳定运行的操作。
        // 实测（ColorOS / OPPO Pad，卡片可见的正常版本）：
        //   · 锁定 + 划掉卡片 → 服务、进程、pid 全不变
        //   · 锁定 + 点「清除」→ 服务、进程、pid 全不变
        //   · 未锁定 + 划掉卡片 → enabled_accessibility_services 被清成 null
        // 反过来，如果让 app 不出现在最近任务里（excludeFromRecents / noHistory），
        // 「清除」会把它当成后台进程杀掉并撤销无障碍授权 —— 比不隐藏更糟，已撤回。
        // 系统没有 API 能查到卡片锁没锁，只能让用户自己确认一次，之后不再唠叨。
        lockPanel = new LinearLayout(this);
        lockPanel.setOrientation(LinearLayout.VERTICAL);
        lockPanel.setBackgroundColor(0x1FFF9800);
        int lp = dp(12);
        lockPanel.setPadding(lp, lp, lp, lp);
        lockPanel.setVisibility(View.GONE);

        TextView lockTitle = new TextView(this);
        lockTitle.setText("注意：请把本 app 在「最近任务」里锁定");
        lockTitle.setTextSize(14);
        lockTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        lockPanel.addView(lockTitle);

        TextView lockBody = new TextView(this);
        lockBody.setTextSize(13);
        lockBody.setText("不锁定的话，一旦被划掉或点「清除」，系统会把计时服务一起注销，"
                + "限制就完全失效了 —— 而且界面上看不出任何异常。"
                + "锁定一次即可，之后不用再管。");
        lockPanel.addView(lockBody);

        lockPanel.addView(makeButton("怎么锁定？", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLockHelp();
            }
        }));
        lockPanel.addView(makeButton("已经锁定了，不用再提示", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setLockTipDone(MainActivity.this, true);
                toast("好的，之后不再提示");
                refresh();
            }
        }));
        root.addView(lockPanel);

        addSpace();

        addButton("① 打开无障碍设置", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    toast("请在列表里找到「动画管家」并打开");
                } catch (Throwable t) {
                    toast("打不开设置，请手动进入：设置 → 无障碍");
                }
            }
        });

        addButton("② 选择要限制的 app", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickApps();
            }
        });

        addText("已选 app 与各自每日时长").setTextSize(13);
        appBox = new LinearLayout(this);
        appBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(appBox);

        addSpace();

        addText("默认每日时长（分钟）").setTextSize(13);
        addHint("每个 app 每天最多能看的分钟数，当天用完就锁到第二天 0 点。没有单独设置的 app 都用这个数（默认 30 分钟）；填 0 = 完全不让看。要单独设置某个 app，点上面列表里的「改时长」。");
        minutesView = new EditText(this);
        minutesView.setInputType(InputType.TYPE_CLASS_NUMBER);
        minutesView.setText(String.valueOf(Prefs.limitMin(this)));
        root.addView(minutesView);

        addButton("保存默认时长", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveMinutes();
            }
        });

        addSpace();

        // ---- 只允许观看的时段 ----
        addText("只允许观看的时段（每天生效；不添加 = 不限制）").setTextSize(13);
        addHint("点「添加时段」后滑动选择开始和结束时间（24 小时制），跨夜如 22:00-07:00 直接选即可。"
                + "不在时段内打开目标 app，会立刻退回桌面并锁屏。每日时长按自然日累计，每天 0 点清零。");

        slotBox = new LinearLayout(this);
        slotBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(slotBox);

        addButton("＋ 添加时段", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickNewSlot();
            }
        });

        addSpace();

        addText("到点播放的语音").setTextSize(13);
        promptView = new EditText(this);
        promptView.setInputType(InputType.TYPE_CLASS_TEXT);
        promptView.setText(Prefs.prompt(this));
        root.addView(promptView);

        addButton("试听并保存语音", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String t = promptView.getText().toString().trim();
                if (t.isEmpty()) {
                    toast("请输入要播报的内容");
                    return;
                }
                Prefs.setPrompt(MainActivity.this, t);
                previewVoice(t);
            }
        });

        addSpace();

        addButton("③ 关闭电池优化（防止后台被杀）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestIgnoreBattery();
            }
        });

        addSpace();

        addButton("④ 授权通知使用权（用于停止声音）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
                    toast("在列表里找到「动画管家 · 暂停播放」并打开");
                } catch (Throwable t) {
                    toast("请手动进入：设置 → 通知与状态栏 → 通知使用权");
                }
            }
        });

        addSpace();

        addButton("清零计时 / 解除冷却", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.resetAllAppState(MainActivity.this);
                WatchService.requestReset();
                toast("已清零");
                refresh();
            }
        });

        addButton("恢复音量（若被静音）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                    if (am == null) return;
                    int vol = Prefs.savedVolume(MainActivity.this);
                    if (vol < 0) vol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2;
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
                    Prefs.setMuted(MainActivity.this, false);
                    toast("音量已恢复到 " + vol);
                } catch (Throwable t) {
                    toast("恢复失败，请用音量键手动调");
                }
            }
        });

        addSpace();
        addHint("提示：ColorOS 可能限制后台。若到点没生效，请到 设置 → 应用管理 → 动画管家 → 耗电管理，允许后台活动。");

        if (Build.VERSION.SDK_INT >= 33) {
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    // ---------------- 界面小工具 ----------------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private TextView addTitle(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(24);
        t.setPadding(0, 0, 0, dp(8));
        root.addView(t);
        return t;
    }

    private TextView addText(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(15);
        t.setPadding(0, dp(6), 0, dp(6));
        root.addView(t);
        return t;
    }

    private TextView addHint(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setAlpha(0.7f);
        t.setPadding(0, dp(4), 0, dp(8));
        root.addView(t);
        return t;
    }

    private void addSpace() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(16)));
        root.addView(v);
    }

    private Button makeButton(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private Button addButton(String s, View.OnClickListener l) {
        Button b = makeButton(s, l);
        root.addView(b);
        return b;
    }

    /** 跳到本应用的系统详情页：右上角 ⋮ 里就是「允许受限设置」。 */
    private void openAppDetails() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
            toast("点右上角 ⋮ → 允许受限设置");
        } catch (Throwable t) {
            toast("请手动进入：设置 → 应用 → 动画管家");
        }
    }

    /** 锁定最近任务卡片的操作步骤（各家 ROM 位置不同，给最常见的两种说法）。 */
    private void showLockHelp() {
        new AlertDialog.Builder(this)
                .setTitle("怎么锁定最近任务卡片")
                .setMessage("1. 点屏幕下方的三横键，打开「最近任务」\n"
                        + "2. 找到「动画管家」这张卡片\n"
                        + "3. 点卡片右上角的「更多」（三个点）\n"
                        + "4. 点「锁定」，卡片标题旁会出现一个小锁图标\n\n"
                        + "锁定之后，无论是把它划掉，还是点「清除」，"
                        + "都不会再影响计时服务。\n\n"
                        + "如果找不到「更多」，也可以试试长按卡片，"
                        + "或者把卡片往下拖一点。")
                .setPositiveButton("知道了", null)
                .create()
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ---------------- 状态刷新 ----------------

    private void refresh() {
        int st = SvcState.get(this);
        long now = System.currentTimeMillis();

        StringBuilder sb = new StringBuilder();
        sb.append("计时服务：")
                .append(st == SvcState.ON ? "已开启 ✓"
                        : st == SvcState.BLOCKED ? "勾了但没运行 ✗（看下面的提示）"
                        : "未开启 ✗（看下面的提示）")
                .append("\n");
        boolean notif = false;
        try {
            String enabled = Settings.Secure.getString(
                    getContentResolver(), "enabled_notification_listeners");
            notif = enabled != null && enabled.contains(getPackageName());
        } catch (Throwable ignored) {
        }
        sb.append("停止声音：").append(notif ? "已授权 ✓" : "未授权 ✗（点第④步）").append("\n");
        boolean locked = Prefs.lockTipDone(this);
        sb.append("卡片锁定：").append(locked ? "已确认 ✓" : "未确认（见下面的提示）").append("\n");
        List<Slots.Slot> slots = Prefs.slots(this);
        sb.append("允许时段：").append(slots.isEmpty() ? "不限制" : Slots.labels(slots)).append("\n");
        if (!slots.isEmpty()) {
            sb.append("时段状态：").append(Slots.nowText(slots, now)).append("\n");
        }
        sb.append("默认每日时长：").append(Prefs.limitMin(this)).append(" 分钟（未单独设置的 app 用这个）\n");
        sb.append("触发次数：").append(Prefs.triggerCount(this));
        sb.append("\n最近一次：").append(Prefs.lastTriggerText(this));
        statusView.setText(sb.toString());

        if (st == SvcState.ON) {
            fixPanel.setVisibility(View.GONE);
        } else {
            fixPanel.setVisibility(View.VISIBLE);
            fixText.setText(st == SvcState.BLOCKED
                    ? "无障碍里已经勾了「动画管家 · 使用计时」，但系统没让它运行。\n"
                      + "Android 13 起，侧载/重装过的 app 要先允许「受限设置」：\n"
                      + "点下面的「允许受限设置」→ 右上角 ⋮ → 允许受限设置 → 再回无障碍打开它。\n"
                      + "（每次重装 app 都要重新允许一次）"
                    : "无障碍服务还没开：点下面的「① 打开无障碍设置」，"
                      + "找到「动画管家 · 使用计时」打开。\n"
                      + "如果列表里已经开了、这里还是这个状态，就是被「受限设置」拦住了，"
                      + "先点「允许受限设置」那个按钮。");
        }

        // 只在服务正常跑着的时候提醒锁定：服务都没开，先解决开服务的问题，
        // 两个黄条同时弹出来反而看不清重点。
        lockPanel.setVisibility(
                st == SvcState.ON && !Prefs.lockTipDone(this) ? View.VISIBLE : View.GONE);

        refreshApps();
        refreshSlots();
    }

    // ---------------- 已选 app 与各自时长 ----------------

    private void refreshApps() {
        if (appBox == null) return;
        appBox.removeAllViews();
        final Set<String> t = Prefs.targets(this);
        if (t.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("尚未选择 app（点上面的「② 选择要限制的 app」）");
            tv.setTextSize(13);
            tv.setAlpha(0.7f);
            appBox.addView(tv);
            return;
        }
        final PackageManager pm = getPackageManager();
        final Collator c = Collator.getInstance(Locale.CHINA);
        List<String> list = new ArrayList<String>(t);
        Collections.sort(list, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return c.compare(labelOf(pm, a), labelOf(pm, b));
            }
        });
        long now = System.currentTimeMillis();
        for (final String p : list) {
            final String label = labelOf(pm, p);
            boolean custom = Prefs.hasAppLimit(this, p);
            int lim = Prefs.appLimitMin(this, p);
            long used = Prefs.appUsedMs(this, p, now);
            long blocked = Prefs.appBlockedUntil(this, p);
            StringBuilder info = new StringBuilder();
            if (lim <= 0) {
                info.append("0 分钟（不让看").append(custom ? "，单独设置" : "，默认").append("）");
            } else {
                info.append(lim).append(" 分钟").append(custom ? "（单独设置）" : "（默认）");
            }
            info.append(" · 今日已用 ").append(fmt(used));
            if (blocked > now) {
                info.append(" · 今日已用完，明天 0 点恢复");
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView tv = new TextView(this);
            tv.setText(label + "\n" + info);
            tv.setTextSize(14);
            tv.setPadding(0, dp(8), dp(8), dp(8));
            tv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    editAppLimit(p, label);
                }
            });
            row.addView(tv, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(makeButton("改时长", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    editAppLimit(p, label);
                }
            }));
            appBox.addView(row);
        }
    }

    /** 给某个 app 单独设置每日时长；可恢复默认 */
    private void editAppLimit(final String pkg, final String label) {
        final int cur = Prefs.appLimitMin(this, pkg);
        final boolean custom = Prefs.hasAppLimit(this, pkg);
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setText(String.valueOf(cur));
        et.setSelection(et.getText().length());
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        box.setPadding(pad, dp(4), pad, 0);
        box.addView(et);
        TextView tip = new TextView(this);
        tip.setTextSize(12);
        tip.setAlpha(0.7f);
        tip.setText("单位：分钟（0 ~ 600），每天 0 点清零。填 0 = 完全不让看这个 app（打开就退回桌面并锁屏）。"
                + (custom ? "\n当前是单独设置的时长。" : "\n当前未单独设置，用的是默认时长。")
                + "\n点「恢复默认」= 用默认时长 " + Prefs.limitMin(this) + " 分钟。");
        box.addView(tip);

        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(label + " 的每日时长")
                .setView(box)
                .setPositiveButton("保存", null)
                .setNeutralButton("恢复默认", null)
                .setNegativeButton("取消", null)
                .create();
        dlg.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override
            public void onShow(android.content.DialogInterface di) {
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int val;
                        try {
                            val = Integer.parseInt(et.getText().toString().trim());
                        } catch (Throwable t) {
                            toast("请输入数字");
                            return;
                        }
                        if (val < 0 || val > 600) {
                            toast("请输入 0 ~ 600");
                            return;
                        }
                        int old = Prefs.appLimitMin(MainActivity.this, pkg);
                        boolean changed = val != old || !custom;
                        Prefs.setAppLimitMin(MainActivity.this, pkg, val);
                        if (changed) {
                            // 改了时长就重开这个 app 的一轮计时和冷却
                            Prefs.resetAppState(MainActivity.this, pkg);
                            WatchService.requestReset();
                            toast(label + "：" + (val == 0 ? "已设为不让看" : "已设为每天 " + val + " 分钟")
                                    + "，今日计时从 0 开始");
                        } else {
                            toast(label + "：已设为 " + (val == 0 ? "不让看" : val + " 分钟"));
                        }
                        dlg.dismiss();
                        refresh();
                    }
                });
                dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        Prefs.clearAppLimit(MainActivity.this, pkg);
                        Prefs.resetAppState(MainActivity.this, pkg);
                        WatchService.requestReset();
                        int dl = Prefs.limitMin(MainActivity.this);
                        toast(label + "：已恢复默认每日时长 " + (dl == 0 ? "不让看" : dl + " 分钟"));
                        dlg.dismiss();
                        refresh();
                    }
                });
            }
        });
        dlg.show();
    }

    // ---------------- 允许时段 ----------------

    private void refreshSlots() {
        if (slotBox == null) return;
        slotBox.removeAllViews();
        List<Slots.Slot> list = Prefs.slots(this);
        if (list.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("当前：不限制（任何时间都能看）");
            tv.setTextSize(13);
            tv.setAlpha(0.7f);
            slotBox.addView(tv);
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            final int idx = i;
            final Slots.Slot s = list.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView tv = new TextView(this);
            tv.setText("每天 " + Slots.label(s));
            tv.setTextSize(15);
            tv.setPadding(0, dp(10), 0, dp(10));
            tv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    pickEditSlot(idx);
                }
            });
            row.addView(tv, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(makeButton("修改", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    pickEditSlot(idx);
                }
            }));
            row.addView(makeButton("删除", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    deleteSlot(idx);
                }
            }));
            slotBox.addView(row);
        }
    }

    private interface TimePicked {
        void onPicked(int hour, int minute);
    }

    /** 弹出 24 小时制时间选择器（时钟表盘 / 滚轮，可直接点或滑动） */
    private void pickTime(String title, int hour, int minute, final TimePicked cb) {
        TimePickerDialog d = new TimePickerDialog(this,
                new TimePickerDialog.OnTimeSetListener() {
                    @Override
                    public void onTimeSet(TimePicker view, int h, int m) {
                        cb.onPicked(h, m);
                    }
                }, hour, minute, true);
        d.setTitle(title);
        d.show();
    }

    /** 新增时段：先选开始时间，再选结束时间 */
    private void pickNewSlot() {
        Calendar c = Calendar.getInstance();
        final int sh = c.get(Calendar.HOUR_OF_DAY);
        toast("第 1 步：选择开始时间");
        pickTime("选择开始时间", sh, 0, new TimePicked() {
            @Override
            public void onPicked(int h1, int m1) {
                final int start = h1 * 60 + m1;
                toast("第 2 步：选择结束时间");
                pickTime("选择结束时间", (h1 + 1) % 24, m1, new TimePicked() {
                    @Override
                    public void onPicked(int h2, int m2) {
                        int end = h2 * 60 + m2;
                        if (start == end) {
                            toast("开始和结束时间不能相同");
                            return;
                        }
                        Slots.Slot slot = new Slots.Slot(start, end);
                        List<Slots.Slot> list = Prefs.slots(MainActivity.this);
                        if (Slots.indexOfSame(list, slot) >= 0) {
                            toast("这个时段已经有了");
                            return;
                        }
                        list.add(slot);
                        Slots.sort(list);
                        Prefs.setSlotsRaw(MainActivity.this, Slots.join(list));
                        toast("已添加：每天 " + Slots.label(slot));
                        refresh();
                    }
                });
            }
        });
    }

    /** 修改已有时间段：依次重新选开始、结束时间 */
    private void pickEditSlot(int idx) {
        List<Slots.Slot> list = Prefs.slots(this);
        if (idx < 0 || idx >= list.size()) return;
        final Slots.Slot old = list.get(idx);
        final int editIdx = idx;
        toast("修改开始时间");
        pickTime("修改开始时间", old.start / 60, old.start % 60, new TimePicked() {
            @Override
            public void onPicked(int h1, int m1) {
                final int start = h1 * 60 + m1;
                toast("修改结束时间");
                pickTime("修改结束时间", old.end / 60, old.end % 60, new TimePicked() {
                    @Override
                    public void onPicked(int h2, int m2) {
                        int end = h2 * 60 + m2;
                        if (start == end) {
                            toast("开始和结束时间不能相同");
                            return;
                        }
                        Slots.Slot slot = new Slots.Slot(start, end);
                        List<Slots.Slot> cur = Prefs.slots(MainActivity.this);
                        for (int i = 0; i < cur.size(); i++) {
                            if (i == editIdx) continue;
                            Slots.Slot x = cur.get(i);
                            if (x.start == slot.start && x.end == slot.end) {
                                toast("这个时段已经有了");
                                return;
                            }
                        }
                        if (editIdx < 0 || editIdx >= cur.size()) return;
                        cur.set(editIdx, slot);
                        Slots.sort(cur);
                        Prefs.setSlotsRaw(MainActivity.this, Slots.join(cur));
                        toast("已修改为：每天 " + Slots.label(slot));
                        refresh();
                    }
                });
            }
        });
    }

    private void deleteSlot(int idx) {
        List<Slots.Slot> list = Prefs.slots(this);
        if (idx < 0 || idx >= list.size()) return;
        Slots.Slot s = list.remove(idx);
        Prefs.setSlotsRaw(this, Slots.join(list));
        toast("已删除时段：" + Slots.label(s));
        refresh();
    }

    private String fmt(long ms) {
        long s = ms / 1000;
        return (s / 60) + " 分 " + (s % 60) + " 秒";
    }

    private String labelOf(PackageManager pm, String pkg) {
        try {
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Throwable t) {
            return pkg;
        }
    }

    private void saveMinutes() {
        int v;
        try {
            v = Integer.parseInt(minutesView.getText().toString().trim());
        } catch (Throwable t) {
            toast("请输入数字");
            return;
        }
        if (v < 0 || v > 600) {
            toast("请输入 0 ~ 600");
            return;
        }
        int old = Prefs.limitMin(this);
        Prefs.get(this).edit().putInt(Prefs.KEY_LIMIT_MIN, v).apply();
        if (v != old) {
            // 默认时长变了：把没有单独设置的 app 重新开一轮（单独设置过的不受影响）。
            // 不清零的话，之前用掉的时间会算进新限额里，
            // 看起来像「压根没过 N 分钟就被限制了」。
            for (String p : Prefs.targets(this)) {
                if (!Prefs.hasAppLimit(this, p)) Prefs.resetAppState(this, p);
            }
            WatchService.requestReset();
            toast("已保存默认每日时长：" + (v == 0 ? "不让看" : v + " 分钟")
                    + "，未单独设置的 app 今日计时从 0 开始");
        } else {
            toast("已保存默认每日时长：" + (v == 0 ? "不让看" : v + " 分钟"));
        }
        refresh();
    }

    private void requestIgnoreBattery() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                toast("已经是免优化状态了");
                return;
            }
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable t2) {
                toast("请手动到 电池设置 里允许后台运行");
            }
        }
    }

    private void previewVoice(final String text) {
        try {
            if (previewTts != null) {
                previewTts.stop();
                previewTts.shutdown();
                previewTts = null;
            }
            previewTts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    if (status == TextToSpeech.SUCCESS && previewTts != null) {
                        previewTts.setLanguage(Locale.CHINA);
                        try {
                            previewTts.setSpeechRate(0.92f);
                        } catch (Throwable ignored) {
                        }
                        previewTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "preview");
                    } else {
                        toast("语音引擎不可用，试听失败");
                    }
                }
            });
        } catch (Throwable t) {
            toast("试听失败");
        }
    }

    @Override
    protected void onDestroy() {
        try {
            if (previewTts != null) {
                previewTts.stop();
                previewTts.shutdown();
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    // ---------------- 选择 app ----------------

    private void pickApps() {
        final PackageManager pm = getPackageManager();
        final Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<ResolveInfo> ris;
                try {
                    ris = pm.queryIntentActivities(main, 0);
                } catch (Throwable t) {
                    ris = new ArrayList<ResolveInfo>();
                }
                final List<String> pkgs = new ArrayList<String>();
                final List<String> labels = new ArrayList<String>();
                Set<String> seen = new HashSet<String>();
                for (ResolveInfo ri : ris) {
                    if (ri.activityInfo == null) continue;
                    String p = ri.activityInfo.packageName;
                    if (p == null || p.equals(getPackageName()) || seen.contains(p)) continue;
                    seen.add(p);
                    pkgs.add(p);
                    labels.add(String.valueOf(ri.loadLabel(pm)));
                }
                final Collator c = Collator.getInstance(Locale.CHINA);
                Integer[] idx = new Integer[pkgs.size()];
                for (int i = 0; i < idx.length; i++) idx[i] = i;
                final List<Integer> order = new ArrayList<Integer>();
                Collections.addAll(order, idx);
                Collections.sort(order, new Comparator<Integer>() {
                    @Override
                    public int compare(Integer a, Integer b) {
                        return c.compare(labels.get(a), labels.get(b));
                    }
                });

                final List<String> sPkg = new ArrayList<String>();
                final List<String> sLabel = new ArrayList<String>();
                for (Integer i : order) {
                    sPkg.add(pkgs.get(i));
                    sLabel.add(labels.get(i));
                }

                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        showPicker(sPkg, sLabel);
                    }
                });
            }
        }).start();
    }

    private void showPicker(final List<String> pkgs, List<String> labels) {
        if (pkgs.isEmpty()) {
            toast("没有读到应用列表");
            return;
        }
        final Set<String> current = Prefs.targets(this);
        final String[] items = labels.toArray(new String[0]);
        final boolean[] checked = new boolean[pkgs.size()];
        for (int i = 0; i < pkgs.size(); i++) {
            checked[i] = current.contains(pkgs.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("选择要限制的 app")
                .setMultiChoiceItems(items, checked, new android.content.DialogInterface.OnMultiChoiceClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which, boolean isChecked) {
                        checked[which] = isChecked;
                    }
                })
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        Set<String> sel = new HashSet<String>();
                        for (int i = 0; i < checked.length; i++) {
                            if (checked[i]) sel.add(pkgs.get(i));
                        }
                        Prefs.setTargets(MainActivity.this, sel);
                        Prefs.resetAllAppState(MainActivity.this);
                        WatchService.requestReset();
                        toast("已保存 " + sel.size() + " 个 app");
                        refresh();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
