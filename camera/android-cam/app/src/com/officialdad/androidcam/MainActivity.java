package com.officialdad.androidcam;

import android.app.Activity;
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
        debugInfo = new WifiDebugInfo(this);

        View cardInfo = findViewById(R.id.card_info);
        if (cardInfo != null) {
            cardInfo.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    copyAddress();
                }
            });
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
        int port = wdEnabled ? debugInfo.getPort() : 0;

        if (ip == null || ip.length() == 0) {
            tvAddr.setText(R.string.info_no_wifi);
            if (wdEnabled) {
                tvStatus.setText(R.string.info_status_no_wifi_port);
            } else {
                tvStatus.setText(R.string.info_status_disabled);
            }
            wdEnabledSince = 0;
        } else if (!wdEnabled) {
            tvAddr.setText(ip);
            tvStatus.setText(R.string.info_status_disabled);
            wdEnabledSince = 0;
        } else if (port > 0) {
            tvAddr.setText(ip + ":" + port);
            tvStatus.setText(getString(R.string.info_port_found, port));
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
        boolean wdEnabled = debugInfo.isWifiDebugEnabled();
        int port = wdEnabled ? debugInfo.getPort() : 0;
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
}
