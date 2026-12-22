package com.officialdad.androidcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;

/**
 * Launcher-экран «ADB Wi-Fi Коннектор».
 * Показывает IP-адрес Wi-Fi телефона и порт беспроводной отладки, а также
 * открывает либо общий экран «Для разработчиков», либо сразу фрагмент
 * «Отладка по Wi-Fi». Сервисы CamService/AudioService эту активность никогда
 * не запускают — её открывает только пользователь из списка приложений.
 */
public class MainActivity extends Activity {

    private static final String HINT = "Включите «Для разработчиков» (7 нажатий по версии MIUI/HyperOS), затем вернитесь и снова нажмите кнопку";
    private static final String SETTINGS_PKG = "com.android.settings";
    private static final String SUB_SETTINGS = "com.android.settings.SubSettings";
    private static final String WIRELESS_FRAGMENT = "com.android.settings.development.WirelessDebuggingFragment";

    private boolean leftScreen = false;
    private boolean resumed = false;
    private WifiDebugInfo debugInfo;
    private TextView tvAddr;
    private TextView tvStatus;
    private View btnLegacy;
    private TextView tvLegacy;
    private boolean legacyBusy = false;
    private boolean legacyOn = false;
    private long wdEnabledSince = 0;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final Runnable uiRefresher = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            updateDebugInfoUi();
            uiHandler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvAddr = (TextView) findViewById(R.id.tv_addr);
        tvStatus = (TextView) findViewById(R.id.tv_status);
        btnLegacy = findViewById(R.id.btn_legacy);
        tvLegacy = (TextView) findViewById(R.id.tv_legacy);
        debugInfo = new WifiDebugInfo(this);

        View cardInfo = findViewById(R.id.card_info);
        if (cardInfo != null) {
            cardInfo.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    copyAddress();
                }
            });
            cardInfo.requestFocus();
        }

        View btnAdd = findViewById(R.id.btn_add);
        if (btnAdd != null) {
            btnAdd.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openDeveloperSettings();
                }
            });
        }

        View btnWifi = findViewById(R.id.btn_wifi);
        if (btnWifi != null) {
            btnWifi.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openWifiDebugging();
                }
            });
        }

        if (btnLegacy != null) {
            btnLegacy.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onLegacyButtonClick();
                }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (debugInfo != null) debugInfo.start();
        wdEnabledSince = 0;
        uiHandler.removeCallbacks(uiRefresher);
        uiHandler.post(uiRefresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        leftScreen = true;
        uiHandler.removeCallbacks(uiRefresher);
        if (debugInfo != null) debugInfo.stop();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(uiRefresher);
        if (debugInfo != null) debugInfo.destroy();
        super.onDestroy();
    }

    private void updateDebugInfoUi() {
        if (debugInfo == null || tvAddr == null || tvStatus == null) return;
        String ip = debugInfo.getIp();
        boolean wdEnabled = debugInfo.isWifiDebugEnabled();
        int port = debugInfo.getPort();

        // Синхронизируем состояние legacy-переключателя с фактическим портом 5555.
        if (debugInfo.isLegacyMode() && !legacyBusy) {
            legacyOn = true;
            setLegacyButtonText();
        } else if (!debugInfo.isLegacyMode() && !legacyBusy && legacyOn) {
            // Порт 5555 больше не активен (например, отключён с ПК) — возвращаем кнопку.
            legacyOn = false;
            setLegacyButtonText();
        }

        if (ip == null || ip.length() == 0) {
            tvAddr.setText(R.string.info_no_wifi);
            if (wdEnabled) {
                tvStatus.setText(R.string.info_status_no_wifi_port);
            } else {
                tvStatus.setText(R.string.info_status_disabled);
            }
            wdEnabledSince = 0;
        } else if (port > 0) {
            tvAddr.setText(ip + ":" + port);
            if (debugInfo.isLegacyMode()) {
                tvStatus.setText(getString(R.string.info_legacy_found, port));
            } else {
                tvStatus.setText(getString(R.string.info_port_found, port));
            }
            wdEnabledSince = 0;
        } else if (!wdEnabled) {
            tvAddr.setText(ip);
            tvStatus.setText(R.string.info_status_disabled);
            wdEnabledSince = 0;
        } else {
            tvAddr.setText(ip);
            long now = SystemClock.elapsedRealtime();
            if (wdEnabledSince == 0) wdEnabledSince = now;
            if (now - wdEnabledSince > 5000) {
                tvStatus.setText(R.string.info_status_not_found);
            } else {
                tvStatus.setText(R.string.info_status_checking);
            }
        }
    }

    private void copyAddress() {
        if (debugInfo == null) return;
        String ip = debugInfo.getIp();
        if (ip == null || ip.length() == 0) {
            Toast.makeText(this, R.string.info_nothing_to_copy, Toast.LENGTH_SHORT).show();
            return;
        }
        int port = debugInfo.getPort();
        String text = port > 0 ? ip + ":" + port : ip;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("ADB Wi-Fi", text));
            Toast.makeText(this, getString(port > 0 ? R.string.info_copied : R.string.info_copied_ip, text), Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, getString(R.string.info_copied_ip, text), Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isDevSettingsEnabled() {
        try {
            return Settings.Global.getInt(
                    getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Открывает общий экран «Для разработчиков». */
    private void openDeveloperSettings() {
        leftScreen = false;
        boolean enabled = isDevSettingsEnabled();

        // 1) Параметры разработчика выключены.
        //    На HyperOS/MIUI экран «Для разработчиков» недоступен, пока их не включат,
        //    поэтому сразу ведём в «О телефоне» с подсказкой. На чистом Android
        //    открываем экран «Для разработчиков»; если он молча не открылся — fallback.
        if (!enabled) {
            String man = String.valueOf(Build.MANUFACTURER).toLowerCase();
            String brand = String.valueOf(Build.BRAND).toLowerCase();
            boolean xiaomiFamily = man.contains("xiaomi") || man.contains("redmi") || man.contains("poco")
                    || brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco");
            if (xiaomiFamily) {
                if (startSettingsAction(Settings.ACTION_DEVICE_INFO_SETTINGS)) {
                    Toast.makeText(MainActivity.this, HINT, Toast.LENGTH_LONG).show();
                    return;
                }
            }
            if (startSettingsAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) {
                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!leftScreen && !isFinishing()) {
                            startSettingsAction(Settings.ACTION_DEVICE_INFO_SETTINGS);
                            Toast.makeText(MainActivity.this, HINT, Toast.LENGTH_LONG).show();
                        }
                    }
                }, 900);
                return;
            }
        }

        // 2) Основной путь — общий экран «Для разработчиков».
        if (startSettingsAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) return;

        // 3) Последний запасной вариант — «О телефоне».
        if (startSettingsAction(Settings.ACTION_DEVICE_INFO_SETTINGS)) return;

        Toast.makeText(this, "Не удалось открыть параметры разработчика", Toast.LENGTH_SHORT).show();
    }

    /**
     * Открывает сразу экран «Отладка по Wi-Fi».
     * На Android/MIUI это экспортированный SubSettings с фрагментом
     * WirelessDebuggingFragment; если производитель его не поддерживает,
     * возвращаемся к общему экрану «Для разработчиков».
     */
    private void openWifiDebugging() {
        leftScreen = false;
        if (!isDevSettingsEnabled()) {
            openDeveloperSettings();
            return;
        }
        try {
            Intent i = new Intent();
            i.setClassName(SETTINGS_PKG, SUB_SETTINGS);
            i.putExtra(":settings:show_fragment", WIRELESS_FRAGMENT);
            i.putExtra(":settings:show_fragment_title", "Отладка по Wi-Fi");
            i.putExtra(":settings:show_fragment_as_subsetting", true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return;
        } catch (Throwable ignored) {
            // ниже — запасной переход через общий экран параметров разработчика
        }
        if (startSettingsAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) {
            Toast.makeText(this, R.string.wifi_fallback_toast, Toast.LENGTH_LONG).show();
            return;
        }
        openDeveloperSettings();
    }

    private boolean startSettingsAction(String action) {
        try {
            Intent i = new Intent(action);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Переключатель «Включить/Отключить» сетевого ADB (порт 5555) для старых телефонов
     * без встроенной «Отладки по Wi-Fi». Для включения и выключения нужен root.
     * Если порт уже активен — кнопка отключает; иначе — включает.
     */
    private void onLegacyButtonClick() {
        if (legacyBusy) return;
        // Обновляем фактическое состояние по данным WifiDebugInfo (legacy-детект 5555).
        if (debugInfo != null && debugInfo.isLegacyMode()) {
            legacyOn = true;
        }
        if (legacyOn) {
            startLegacyAdbDisable();
        } else {
            startLegacyAdbEnable();
        }
    }

    private void setLegacyButtonText() {
        if (btnLegacy == null) return;
        TextView label = null;
        if (btnLegacy instanceof android.widget.LinearLayout) {
            android.widget.LinearLayout ll = (android.widget.LinearLayout) btnLegacy;
            if (ll.getChildCount() > 0 && ll.getChildAt(0) instanceof TextView) {
                label = (TextView) ll.getChildAt(0);
            }
        }
        if (label == null) return;
        if (legacyOn) {
            label.setText(R.string.btn_legacy_off);
        } else {
            label.setText(R.string.btn_legacy);
        }
    }

    /** Сетевой ADB без «Отладки по Wi-Fi»: телефоны в простом режиме adbd слушают порт 5555. */
    private void startLegacyAdbEnable() {
        if (legacyBusy) return;
        if (debugInfo != null && debugInfo.isLegacyMode()) {
            legacyOn = true;
            setLegacyButtonText();
            showLegacyResult("ok");
            return;
        }
        String ip = debugInfo != null ? debugInfo.getIp() : null;
        if (ip == null || ip.length() == 0) {
            Toast.makeText(this, R.string.info_no_wifi, Toast.LENGTH_SHORT).show();
            return;
        }
        legacyBusy = true;
        if (btnLegacy != null) btnLegacy.setEnabled(false);
        if (tvLegacy != null) tvLegacy.setText(R.string.legacy_checking_root);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String result = tryRootTcpip5555();
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        legacyBusy = false;
                        if (btnLegacy != null) btnLegacy.setEnabled(true);
                        if ("ok".equals(result)) {
                            legacyOn = true;
                            setLegacyButtonText();
                        }
                        showLegacyResult(result);
                    }
                });
            }
        }).start();
    }

    /** Отключение сетевого ADB (порт 5555) через root. */
    private void startLegacyAdbDisable() {
        if (legacyBusy) return;
        legacyBusy = true;
        if (btnLegacy != null) btnLegacy.setEnabled(false);
        if (tvLegacy != null) tvLegacy.setText(R.string.legacy_checking_stop);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String result = tryRootTcpip0();
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        legacyBusy = false;
                        if (btnLegacy != null) btnLegacy.setEnabled(true);
                        if ("ok".equals(result)) {
                            legacyOn = false;
                            setLegacyButtonText();
                            if (debugInfo != null) debugInfo.resetLegacyPort();
                            if (tvLegacy != null) tvLegacy.setText(R.string.legacy_caption);
                            Toast.makeText(MainActivity.this, R.string.legacy_off_toast, Toast.LENGTH_LONG).show();
                            updateDebugInfoUi();
                        } else {
                            showLegacyResult(result);
                        }
                    }
                });
            }
        }).start();
    }

    /**
     * Снимает root-командой сетевой adb: setprop service.adb.tcp.port 0; stop adbd; start adbd.
     * Возвращает "ok", "noroot" или "error".
     */
    private String tryRootTcpip0() {
        if (WifiDebugInfo.isLocalPortOpen(5555) == false) return "ok";
        Process p = null;
        try {
            final Process proc = Runtime.getRuntime().exec(new String[]{
                    "su", "-c", "setprop service.adb.tcp.port 0; stop adbd; start adbd"});
            p = proc;
            Thread killer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(15000);
                        proc.destroy();
                    } catch (Throwable ignored) {
                    }
                }
            });
            killer.setDaemon(true);
            killer.start();
            String out = readStream(proc.getInputStream());
            proc.waitFor();
            killer.interrupt();
            if (out == null || !out.contains("uid=0")) return "noroot";
            for (int i = 0; i < 20; i++) {
                if (!WifiDebugInfo.isLocalPortOpen(5555)) {
                    return "ok";
                }
                try { Thread.sleep(250); } catch (InterruptedException e) { break; }
            }
            return "error";
        } catch (Throwable t) {
            return p == null ? "noroot" : "error";
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    /** Возвращает "ok", "noroot" или "error". */
    private String tryRootTcpip5555() {
        if (WifiDebugInfo.isLocalPortOpen(5555)) {
            if (debugInfo != null) debugInfo.markLegacyPort(5555);
            return "ok";
        }
        Process p = null;
        try {
            final Process proc = Runtime.getRuntime().exec(new String[]{
                    "su", "-c", "id; setprop service.adb.tcp.port 5555; stop adbd; start adbd"});
            p = proc;
            Thread killer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(15000);
                        proc.destroy();
                    } catch (Throwable ignored) {
                    }
                }
            });
            killer.setDaemon(true);
            killer.start();
            String out = readStream(proc.getInputStream());
            proc.waitFor();
            killer.interrupt();
            if (out == null || !out.contains("uid=0")) return "noroot";
            for (int i = 0; i < 20; i++) {
                if (WifiDebugInfo.isLocalPortOpen(5555)) {
                    if (debugInfo != null) debugInfo.markLegacyPort(5555);
                    return "ok";
                }
                try { Thread.sleep(250); } catch (InterruptedException e) { break; }
            }
            return "error";
        } catch (Throwable t) {
            return p == null ? "noroot" : "error";
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String readStream(InputStream in) {
        if (in == null) return "";
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private void showLegacyResult(String result) {
        if ("ok".equals(result)) {
            if (tvLegacy != null) tvLegacy.setText(R.string.legacy_done);
            String ip = debugInfo != null ? debugInfo.getIp() : null;
            Toast.makeText(this, getString(R.string.legacy_ok_toast, ip == null ? "IP телефона" : ip), Toast.LENGTH_LONG).show();
            updateDebugInfoUi();
        } else if ("noroot".equals(result)) {
            if (tvLegacy != null) tvLegacy.setText(R.string.legacy_caption);
            new AlertDialog.Builder(this)
                    .setTitle(R.string.legacy_no_root_title)
                    .setMessage(getString(R.string.legacy_no_root_msg) + "\n\n" + getString(R.string.legacy_howto))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        } else {
            if (tvLegacy != null) tvLegacy.setText(R.string.legacy_caption);
            new AlertDialog.Builder(this)
                    .setTitle(R.string.legacy_fail_title)
                    .setMessage(getString(R.string.legacy_fail_msg) + "\n\n" + getString(R.string.legacy_howto))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        }
    }
}
