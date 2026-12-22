package com.officialdad.androidcam;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Показывает IP-адрес Wi-Fi телефона и порт беспроводной отладки.
 *
 * Порт не хранится в настройках и недоступен обычному приложению напрямую
 * (IAdbManager.getAdbWirelessPort защищён системным разрешением MANAGE_DEBUGGING).
 * Поэтому порт берётся из mDNS-сервиса _adb-tls-connect._tcp через NsdManager,
 * а затем проверяется локальным TCP-подключением: в mDNS-кеше бывают записи
 * прошлых сессий отладки с уже закрытым портом.
 */
public class WifiDebugInfo {

    private static final String TAG = "AdbWifiInfo";
    private static final String SERVICE_TYPE = "_adb-tls-connect._tcp.";
    private static final long REFRESH_MS = 2000;

    private final Context appContext;
    private final NsdManager nsd;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();

    private final Map<String, Integer> validPorts = new LinkedHashMap<String, Integer>();
    private final Set<String> resolving = new HashSet<String>();
    private final Map<String, Long> retryAfter = new HashMap<String, Long>();

    private volatile String ip;
    private volatile Set<String> localIps = Collections.emptySet();
    private volatile int port;
    private volatile int legacyPort;
    private volatile boolean legacyChecking;
    private volatile boolean running;

    private String lastIp;
    private Boolean lastWifiDebugEnabled;
    private NsdManager.DiscoveryListener discoveryListener;

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            refreshState();
            handler.postDelayed(this, REFRESH_MS);
        }
    };

    private final Runnable retryStart = new Runnable() {
        @Override
        public void run() {
            if (running && discoveryListener == null) startDiscovery();
        }
    };

    private final Runnable restartScan = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (port <= 0 && isWifiDebugEnabled()) {
                stopDiscovery();
                startDiscovery();
            }
            handler.postDelayed(this, 8000);
        }
    };

    private NsdManager.ResolveListener newResolveListener(final String requestedName) {
        return new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                if (requestedName != null) {
                    synchronized (lock) {
                        resolving.remove(requestedName);
                        retryAfter.put(requestedName, SystemClock.elapsedRealtime());
                    }
                }
                Log.d(TAG, "resolve failed name=" + requestedName + " error=" + errorCode);
            }

            @Override
            public void onServiceResolved(NsdServiceInfo serviceInfo) {
                if (serviceInfo == null) return;
                final String name = requestedName != null ? requestedName : serviceName(serviceInfo);
                if (name != null) {
                    synchronized (lock) {
                        resolving.remove(name);
                    }
                }
                final int candidatePort = serviceInfo.getPort();
                final String host = hostOf(serviceInfo);
                Log.d(TAG, "resolved name=" + name + " host=" + host + " port=" + candidatePort);
                if (candidatePort <= 0) return;
                boolean hostOk = host == null || host.isEmpty();
                if (!hostOk) {
                    String h = host;
                    if (h.startsWith("/")) h = h.substring(1);
                    h = h.replace("[", "").replace("]", "");
                    Set<String> locals = localIps;
                    if (h.equals(ip) || locals.contains(h)) hostOk = true;
                }
                if (!hostOk) {
                    Log.d(TAG, "skip port " + candidatePort + ": not this device (" + host + ")");
                    return;
                }
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean alive = isLocalPortOpen(candidatePort);
                        Log.d(TAG, "port " + candidatePort + " alive=" + alive);
                        if (!alive || !running) return;
                        synchronized (lock) {
                            validPorts.put(name == null ? String.valueOf(candidatePort) : name, candidatePort);
                        }
                        recomputePort();
                    }
                });
            }
        };
    }

    public WifiDebugInfo(Context context) {
        this.appContext = context.getApplicationContext();
        this.nsd = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
    }

    public void start() {
        running = true;
        lastIp = null;
        lastWifiDebugEnabled = null;
        refreshState();
        handler.removeCallbacks(refresher);
        handler.removeCallbacks(restartScan);
        handler.postDelayed(refresher, REFRESH_MS);
        handler.postDelayed(restartScan, 8000);
        startDiscovery();
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(refresher);
        handler.removeCallbacks(restartScan);
        handler.removeCallbacks(retryStart);
        stopDiscovery();
    }

    public void destroy() {
        stop();
        executor.shutdownNow();
    }

    public String getIp() {
        return ip;
    }

    public int getPort() {
        return port > 0 ? port : legacyPort;
    }

    /** Порт найден в старом режиме adbd (adb tcpip 5555), без mDNS-службы отладки по Wi-Fi. */
    public boolean isLegacyMode() {
        return port <= 0 && legacyPort > 0;
    }

    /** Запомнить включённый старый режим, чтобы карточка сразу показала IP:5555. */
    public void markLegacyPort(int p) {
        legacyPort = p > 0 ? p : 0;
    }

    /** Сбросить legacy-порт (после отключения root-командой). */
    public void resetLegacyPort() {
        legacyPort = 0;
        if (port <= 0) {
            // если mDNS-порта нет — legacy-детект перезапустится сам через refreshState
        }
    }

    public boolean isWifiDebugEnabled() {
        try {
            return Settings.Global.getInt(appContext.getContentResolver(), "adb_wifi_enabled", 0) == 1;
        } catch (Throwable t) {
            // Если настройку прочитать нельзя, не утверждаем, что отладка выключена.
            return true;
        }
    }

    private void refreshState() {
        final String newIp = findWifiIpv4();
        final Set<String> locals = new HashSet<String>();
        if (newIp != null) locals.add(newIp);
        collectLocalIpv4s(locals);
        localIps = locals;
        ip = newIp;

        final boolean wd = isWifiDebugEnabled();
        boolean changed = !equal(lastIp, newIp);
        boolean wdChanged = lastWifiDebugEnabled == null || lastWifiDebugEnabled.booleanValue() != wd;
        lastIp = newIp;
        lastWifiDebugEnabled = Boolean.valueOf(wd);

        if (changed) {
            synchronized (lock) {
                validPorts.clear();
                resolving.clear();
                retryAfter.clear();
            }
            port = 0;
            legacyPort = 0;
        }
        if (!wd) {
            synchronized (lock) {
                validPorts.clear();
            }
            port = 0;
        }
        if ((changed || wdChanged) && running && wd) {
            stopDiscovery();
            startDiscovery();
        }

        // Старые телефоны без «Отладки по Wi-Fi»: после adb tcpip 5555 adbd слушает
        // обычный TCP-порт 5555. Проверяем его, если mDNS-порт не найден.
        if (newIp == null) {
            legacyPort = 0;
        } else if (port <= 0 && legacyPort == 0 && !legacyChecking) {
            legacyChecking = true;
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (running && isLocalPortOpen(5555)) legacyPort = 5555;
                    } finally {
                        legacyChecking = false;
                    }
                }
            });
        }
    }

    private void recomputePort() {
        int chosen = 0;
        synchronized (lock) {
            for (Integer p : validPorts.values()) {
                if (p != null && p.intValue() > 0) chosen = p.intValue();
            }
        }
        port = chosen;
    }

    private void startDiscovery() {
        if (!running || nsd == null || discoveryListener != null) return;
        if (!isWifiDebugEnabled()) return;
        final NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String regType) {
                Log.d(TAG, "discovery started " + regType);
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (serviceInfo == null) return;
                String type = String.valueOf(serviceInfo.getServiceType());
                if (!type.startsWith("_adb-tls-connect")) return;
                String name = serviceName(serviceInfo);
                if (name == null) return;
                long now = SystemClock.elapsedRealtime();
                synchronized (lock) {
                    if (resolving.contains(name)) return;
                    Long last = retryAfter.get(name);
                    if (last != null && now - last.longValue() < 2500) return;
                    resolving.add(name);
                }
                try {
                    nsd.resolveService(serviceInfo, newResolveListener(name));
                } catch (Throwable t) {
                    synchronized (lock) {
                        resolving.remove(name);
                        retryAfter.put(name, now);
                    }
                    Log.w(TAG, "resolveService threw", t);
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                String name = serviceName(serviceInfo);
                if (name == null) return;
                synchronized (lock) {
                    resolving.remove(name);
                    retryAfter.remove(name);
                    validPorts.remove(name);
                }
                recomputePort();
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                Log.d(TAG, "discovery stopped " + serviceType);
                if (discoveryListener == this) discoveryListener = null;
                if (running) handler.postDelayed(retryStart, 1000);
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "discovery start failed error=" + errorCode);
                try { nsd.stopServiceDiscovery(this); } catch (Throwable ignored) {}
                if (discoveryListener == this) discoveryListener = null;
                if (running) handler.postDelayed(retryStart, 3000);
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "discovery stop failed error=" + errorCode);
                if (discoveryListener == this) discoveryListener = null;
                if (running) handler.postDelayed(retryStart, 3000);
            }
        };
        discoveryListener = listener;
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Throwable t) {
            discoveryListener = null;
            Log.w(TAG, "discoverServices threw", t);
            if (running) handler.postDelayed(retryStart, 3000);
        }
    }

    private void stopDiscovery() {
        NsdManager.DiscoveryListener listener = discoveryListener;
        discoveryListener = null;
        synchronized (lock) {
            resolving.clear();
            retryAfter.clear();
        }
        if (listener != null && nsd != null) {
            try { nsd.stopServiceDiscovery(listener); } catch (Throwable ignored) {}
        }
    }

    private static String serviceName(NsdServiceInfo info) {
        if (info == null) return null;
        try {
            return info.getServiceName();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String hostOf(NsdServiceInfo info) {
        String host = "";
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                java.util.List<InetAddress> list = info.getHostAddresses();
                if (list != null) {
                    for (InetAddress a : list) {
                        if (a instanceof Inet4Address) {
                            host = a.getHostAddress();
                            break;
                        }
                    }
                    if (host.isEmpty() && !list.isEmpty() && list.get(0) != null) {
                        host = list.get(0).getHostAddress();
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (host.isEmpty()) {
            try {
                InetAddress a = info.getHost();
                if (a != null) host = a.getHostAddress();
            } catch (Throwable ignored) {}
        }
        return host;
    }

    public static boolean isLocalPortOpen(int p) {
        if (p <= 0 || p > 65535) return false;
        try {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress("127.0.0.1", p), 350);
                return true;
            } finally {
                try { s.close(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String findWifiIpv4() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                String name = String.valueOf(ni.getName()).toLowerCase();
                boolean wifi = name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("swlan")
                        || name.startsWith("eth") || name.startsWith("en");
                if (!wifi) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "ip scan failed", t);
        }
        return null;
    }

    private static void collectLocalIpv4s(Set<String> out) {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs != null && addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        out.add(a.getHostAddress());
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static boolean equal(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
