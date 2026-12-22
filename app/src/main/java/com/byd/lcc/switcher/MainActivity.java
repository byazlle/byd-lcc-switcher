package com.byd.lcc.switcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final String TARGET_PKG = "com.byd.carsettings";
    private static final String ASSET_NAME = "CarSetting_old.apk";
    private static final String REMOTE_APK = "/data/local/tmp/carsetting_old.apk";
    private static final long OLD_VERSION = 30503058L;
    private static final long NEW_VERSION = 10701206L;
    private static final String ACTION_INSTALL_RESULT = "com.byd.lcc.switcher.INSTALL_RESULT";
    private static final int REQ_UNINSTALL = 1001;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private AdbClient adb;
    private AlertDialog authDialog;
    private volatile boolean busy = false;

    private View statusDot;
    private TextView tvStatus;
    private TextView tvVersion;
    private TextView tvProgress;
    private TextView tvLog;
    private ScrollView logScroll;
    private Button btnConnect;
    private Button btnInstall;
    private Button btnOpen;
    private Button btnRestore;

    private final BroadcastReceiver installReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (status == PackageInstaller.STATUS_SUCCESS) {
                log("✓ 系统安装器：安装成功");
                log("下一步：点【③ 打开设置】→ 驾驶辅助 → 打开【车道巡航辅助】");
            } else {
                log("✗ 系统安装器：失败 status=" + status + " " + (msg == null ? "" : msg));
            }
            refreshVersion();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        statusDot = findViewById(R.id.statusDot);
        tvStatus = findViewById(R.id.tvStatus);
        tvVersion = findViewById(R.id.tvVersion);
        tvProgress = findViewById(R.id.tvProgress);
        tvLog = findViewById(R.id.tvLog);
        logScroll = findViewById(R.id.logScroll);
        btnConnect = findViewById(R.id.btnConnect);
        btnInstall = findViewById(R.id.btnInstall);
        btnOpen = findViewById(R.id.btnOpen);
        btnRestore = findViewById(R.id.btnRestore);

        btnConnect.setOnClickListener(v -> onConnectClick());
        btnInstall.setOnClickListener(v -> onInstallClick());
        btnOpen.setOnClickListener(v -> onOpenClick());
        btnRestore.setOnClickListener(v -> onRestoreClick());

        IntentFilter f = new IntentFilter(ACTION_INSTALL_RESULT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(installReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(installReceiver, f);
        }
        refreshVersion();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshVersion();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            unregisterReceiver(installReceiver);
        } catch (Exception ignored) {
        }
        if (adb != null) adb.disconnect();
        io.shutdownNow();
    }

    // ------------------------------------------------------------------ UI helpers

    private void log(String s) {
        final String line = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + s;
        ui.post(() -> {
            tvLog.append(line + "\n");
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void showAuthDialog() {
        if (authDialog != null && authDialog.isShowing()) return;
        authDialog = new AlertDialog.Builder(this)
                .setTitle("请在车机屏幕上点【允许】")
                .setMessage("车机已弹出「允许 USB 调试吗？」\n\n请勾选“一律允许使用这台计算机进行调试”，然后点【允许】。\n\n点允许后本应用会自动继续连接。")
                .setPositiveButton("知道了", null)
                .create();
        authDialog.show();
    }

    private void dismissAuthDialog() {
        if (authDialog != null && authDialog.isShowing()) authDialog.dismiss();
    }

    private void refreshStatus() {
        boolean on = adb != null && adb.isConnected();
        tvStatus.setText(on ? "ADB 已连接" : "ADB 未连接");
        statusDot.setBackgroundResource(on ? R.drawable.dot_on : R.drawable.dot_off);
        btnConnect.setText(on ? "① ADB 已连接（点击重连）" : "① 连接本机 ADB");
    }

    private void refreshVersion() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(TARGET_PKG, 0);
            long vc = pi.getLongVersionCode();
            String tag;
            if (vc == OLD_VERSION) {
                tag = "旧版设置（可切换 LCC）";
            } else if (vc == NEW_VERSION) {
                tag = "原版平台设置";
            } else {
                tag = "其他版本";
            }
            tvVersion.setText("当前设置版本：" + vc + "  ·  " + tag);
        } catch (Exception e) {
            tvVersion.setText("当前设置版本：读取失败（" + e.getMessage() + "）");
        }
        refreshStatus();
    }

    private void setButtonsEnabled(boolean en) {
        for (Button b : new Button[]{btnConnect, btnInstall, btnOpen, btnRestore}) {
            b.setEnabled(en);
            b.setAlpha(en ? 1f : 0.45f);
        }
    }

    private void runTask(String name, Runnable work) {
        if (busy) {
            log("上一个操作还在进行，请稍候…");
            return;
        }
        busy = true;
        setButtonsEnabled(false);
        io.execute(() -> {
            log("▶ " + name);
            try {
                work.run();
            } catch (Throwable t) {
                log("✗ 出错：" + t);
            } finally {
                ui.post(() -> {
                    busy = false;
                    setButtonsEnabled(true);
                    tvProgress.setText("");
                    refreshVersion();
                });
            }
        });
    }

    private static String mb(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
    }

    // ------------------------------------------------------------------ ADB wiring

    private AdbClient ensureAdbClient() {
        if (adb == null) {
            adb = new AdbClient(new File(getFilesDir(), "adbkey"), new AdbClient.Listener() {
                @Override
                public void onLog(String msg) {
                    log(msg);
                    if (msg.startsWith("ADB 已连接")) {
                        ui.post(() -> {
                            dismissAuthDialog();
                            refreshStatus();
                        });
                    }
                }

                @Override
                public void onNeedAuthorize() {
                    ui.post(MainActivity.this::showAuthDialog);
                }
            });
        }
        return adb;
    }

    private List<String> candidateHosts() {
        List<String> hosts = new ArrayList<>();
        hosts.add("127.0.0.1");
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                if (!ni.isUp()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String ip = a.getHostAddress();
                        if (!hosts.contains(ip)) hosts.add(ip);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return hosts;
    }

    /** 连接本机 adbd（127.0.0.1:5555，失败再试本机其他网卡 IP） */
    private boolean connectOrThrow() throws IOException {
        AdbClient c = ensureAdbClient();
        if (c.isConnected()) return true;
        IOException last = null;
        for (String host : candidateHosts()) {
            try {
                log("连接 " + host + ":5555 …");
                c.connect(host, 5555);
                ui.post(() -> {
                    dismissAuthDialog();
                    refreshStatus();
                });
                return true;
            } catch (IOException e) {
                last = e;
                String m = e.getMessage() == null ? "" : e.getMessage();
                log("  " + host + " 失败：" + m);
                if (m.contains("允许") || m.contains("超时") || m.contains("拒绝") || m.contains("等待车机")) break;
            }
        }
        String msg = last == null ? "未知错误" : last.getMessage();
        throw new IOException("本机 ADB 不可用（" + msg + "）");
    }

    // ------------------------------------------------------------------ actions

    private void onConnectClick() {
        runTask("连接本机 ADB", () -> {
            try {
                connectOrThrow();
                log("✓ ADB 连接成功，可以一键安装 / 恢复了");
            } catch (IOException e) {
                log("✗ 连接失败：" + e.getMessage());
            }
        });
    }

    private void onInstallClick() {
        runTask("安装旧版设置", () -> {
            boolean connected;
            try {
                connected = connectOrThrow();
            } catch (IOException e) {
                log("ADB 不可用：" + e.getMessage());
                connected = false;
            }
            if (!connected) {
                log("改用系统安装器（需要手动点“更新”）…");
                installViaSystemInstaller();
                return;
            }
            installOldViaAdb();
        });
    }

    private long getAssetSize() {
        try {
            android.content.res.AssetFileDescriptor fd = getAssets().openFd(ASSET_NAME);
            long n = fd.getLength();
            fd.close();
            return n;
        } catch (Exception e) {
            try (InputStream in = getAssets().open(ASSET_NAME)) {
                byte[] b = new byte[65536];
                long t = 0;
                int n;
                while ((n = in.read(b)) > 0) t += n;
                return t;
            } catch (IOException e2) {
                return -1;
            }
        }
    }

    private void installOldViaAdb() {
        try {
            long assetSize = getAssetSize();
            long remoteSize = -1;
            AdbClient.ExecResult rs = adb.exec("stat -c %s " + REMOTE_APK, 15000);
            if (rs.exit == 0) {
                try {
                    remoteSize = Long.parseLong(rs.stdout.trim());
                } catch (Exception ignored) {
                }
            }
            if (remoteSize != assetSize) {
                log("推送旧版设置安装包（" + mb(assetSize) + "）…");
                final long[] lastBucket = {-1};
                adb.pushStream(REMOTE_APK, getAssets().open(ASSET_NAME), assetSize, (sent, total) -> {
                    long bucket = sent >> 20; // 每 1MB 刷新一次
                    if (bucket != lastBucket[0]) {
                        lastBucket[0] = bucket;
                        ui.post(() -> tvProgress.setText("正在传输：" + mb(sent) + " / " + mb(total)));
                    }
                });
                log("传输完成");
            } else {
                log("安装包已在车机缓存，跳过传输");
            }
            ui.post(() -> tvProgress.setText("正在安装旧版设置，请稍候…"));
            AdbClient.ExecResult r = adb.exec("pm install -r " + REMOTE_APK, 600000);
            String out = r.text();
            log("pm install 返回（exit=" + r.exit + "）：" + (out.isEmpty() ? "(空)" : out));
            if (out.contains("Success")) {
                log("✓ 旧版设置安装成功");
                log("下一步：点【③ 打开设置】→ 驾驶辅助 → 打开【车道巡航辅助】");
            } else {
                log("✗ 安装失败，见上方输出");
            }
        } catch (Exception e) {
            log("✗ 安装失败：" + e);
        }
    }

    private void installViaSystemInstaller() {
        InputStream in = null;
        OutputStream os = null;
        PackageInstaller.Session session = null;
        try {
            PackageInstaller pi = getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            long size = getAssetSize();
            if (size > 0) p.setSize(size);
            int id = pi.createSession(p);
            session = pi.openSession(id);
            in = getAssets().open(ASSET_NAME);
            os = session.openWrite("base.apk", 0, size > 0 ? size : -1);
            byte[] buf = new byte[65536];
            int n;
            long sent = 0;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                sent += n;
            }
            os.flush();
            try {
                session.fsync(os);
            } catch (Exception ignored) {
            }
            os.close();
            os = null;
            in.close();
            in = null;

            Intent intent = new Intent(ACTION_INSTALL_RESULT).setPackage(getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            PendingIntent pending = PendingIntent.getBroadcast(this, id, intent, flags);
            session.commit(pending.getIntentSender());
            session.close();
            session = null;
            log("已弹出系统安装确认，请点【更新】。");
        } catch (Exception e) {
            log("✗ 系统安装器失败：" + e);
            try {
                if (os != null) os.close();
                if (in != null) in.close();
                if (session != null) session.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void onOpenClick() {
        runTask("打开设置", () -> {
            PackageManager pm = getPackageManager();
            Intent i = pm.getLaunchIntentForPackage(TARGET_PKG);
            if (i == null) {
                log("✗ 未找到设置应用");
                return;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ui.post(() -> {
                try {
                    startActivity(i);
                } catch (Exception e) {
                    log("✗ 打开失败：" + e);
                }
            });
            log("已打开设置。请进入 驾驶辅助 → 打开【车道巡航辅助】，弹窗确认后回到本应用，点【④ 恢复原版设置】。");
        });
    }

    private void onRestoreClick() {
        runTask("恢复原版设置", () -> {
            boolean connected;
            try {
                connected = connectOrThrow();
            } catch (IOException e) {
                log("ADB 不可用：" + e.getMessage());
                connected = false;
            }
            if (!connected) {
                log("改用系统卸载界面恢复（需要手动点确认）…");
                ui.post(this::uninstallViaSystem);
                return;
            }
            try {
                AdbClient.ExecResult r = adb.exec("pm uninstall " + TARGET_PKG, 180000);
                String out = r.text();
                log("pm uninstall 返回（exit=" + r.exit + "）：" + (out.isEmpty() ? "(空)" : out));
                if (out.contains("Success")) {
                    adb.exec("rm -f " + REMOTE_APK, 15000);
                    log("✓ 已恢复系统原版设置");
                } else {
                    log("✗ 恢复失败，见上方输出");
                }
            } catch (Exception e) {
                log("✗ 恢复失败：" + e);
            }
        });
    }

    private void uninstallViaSystem() {
        try {
            Intent i = new Intent(Intent.ACTION_UNINSTALL_PACKAGE);
            i.setData(Uri.parse("package:" + TARGET_PKG));
            i.putExtra(Intent.EXTRA_RETURN_RESULT, true);
            startActivityForResult(i, REQ_UNINSTALL);
        } catch (Exception e) {
            log("✗ 无法打开卸载界面：" + e);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_UNINSTALL) {
            log(resultCode == RESULT_OK ? "✓ 系统卸载完成" : "系统卸载已取消（code=" + resultCode + "）");
            refreshVersion();
        }
    }
}
