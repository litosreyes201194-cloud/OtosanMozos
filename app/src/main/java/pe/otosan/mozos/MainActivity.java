package pe.otosan.mozos;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.app.NotificationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * App de mozos OTOSAN: una ventana web liviana con lo que el navegador no puede hacer:
 *  - imprimir directo a las impresoras de red (puerto 9100) sin la PC
 *  - guardar las fotos de la carta para verlas sin internet (y bajarlas solo con WiFi)
 *  - actualizarse sola: baja la última versión de la app desde Supabase
 */
public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String INICIO = "https://" + HOST + "/mozos.html";
    static final String UPDATE_URL = "https://robaqcezjbshqszxxqws.supabase.co/storage/v1/object/public/apps/mozos.html";
    static final String MARCA = "<!--OTOSAN-MOZOS-->";

    WebView web;
    final ExecutorService impresora = Executors.newSingleThreadExecutor();
    final ExecutorService red = Executors.newFixedThreadPool(3);
    final Handler ui = new Handler(Looper.getMainLooper());
    volatile boolean fotosSoloWifi = true;
    static volatile boolean visible = false;
    TextToSpeech tts;
    ToneGenerator tono;
    Runnable alarmaLoop;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        web.setBackgroundColor(0xFF0B0B0C);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setTextZoom(100);
        // Otosan Local: la app (https://appassets…) puede hablar con el servidor de la caja por la red local (http://192.168.x.x:8787)
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        web.addJavascriptInterface(new Puente(), "OtosanNative");
        web.setWebViewClient(new Cliente());
        if (b != null) web.restoreState(b); else web.loadUrl(INICIO);
        buscarActualizacion();
        tts = new TextToSpeech(this, st -> { if (st == TextToSpeech.SUCCESS) tts.setLanguage(new Locale("es", "PE")); });
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7);
    }

    @Override
    protected void onResume() {
        super.onResume(); visible = true;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(AvisosService.ID_LLAM);      // el llamado se responde en la pantalla de la app
    }

    @Override
    protected void onPause() { visible = false; super.onPause(); }

    void pararTono() {
        if (alarmaLoop != null) ui.removeCallbacks(alarmaLoop);
        alarmaLoop = null;
        try { if (tono != null) { tono.stopTone(); tono.release(); } } catch (Exception e) { /* nada */ }
        tono = null;
        Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (v != null) v.cancel();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); web.saveState(out); }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(window.atrasAndroid&&window.atrasAndroid())?'1':'0'", v -> {
            if (v == null || !v.contains("1")) moveTaskToBack(true);
        });
    }

    @Override
    protected void onDestroy() { pararTono(); if (tts != null) tts.shutdown(); impresora.shutdownNow(); red.shutdownNow(); super.onDestroy(); }

    /* ---------------- archivos de la app y caché de fotos ---------------- */
    class Cliente extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
            Uri u = req.getUrl();
            String host = u.getHost() == null ? "" : u.getHost();
            try {
                if (HOST.equals(host)) {
                    if (u.getPath() != null && u.getPath().endsWith("mozos.html")) return html(paginaActual());
                    return null;
                }
                if ("res.cloudinary.com".equals(host) && "GET".equalsIgnoreCase(req.getMethod())) return foto(u.toString());
            } catch (Exception e) { /* que lo resuelva el WebView */ }
            return null;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (HOST.equals(u.getHost())) return false;
            try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception e) { /* sin app para abrirlo */ }
            return true;
        }
    }

    WebResourceResponse html(byte[] data) {
        return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(data));
    }

    /** versión descargada si es igual o más nueva que la que trae la APK; si no, la de la APK */
    byte[] paginaActual() throws Exception {
        byte[] apk = leer(getAssets().open("mozos.html"));
        File f = new File(getFilesDir(), "mozos.html");
        if (f.exists()) {
            byte[] desc = leer(new FileInputStream(f));
            String d = new String(desc, "UTF-8");
            if (d.contains(MARCA) && compararVersion(version(d), version(new String(apk, "UTF-8"))) >= 0) return desc;
        }
        return apk;
    }

    static String version(String html) {
        Matcher m = Pattern.compile("const VERSION = \"([0-9.]+)\"").matcher(html);
        return m.find() ? m.group(1) : "0";
    }

    static int compararVersion(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? entero(x[i]) : 0, q = i < y.length ? entero(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    static int entero(String s) { try { return Integer.parseInt(s); } catch (Exception e) { return 0; } }

    static byte[] leer(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
            return o.toByteArray();
        } finally { in.close(); }
    }

    File carpetaFotos() { File d = new File(getFilesDir(), "fotos"); if (!d.exists()) d.mkdirs(); return d; }

    WebResourceResponse foto(String url) throws Exception {
        File f = new File(carpetaFotos(), sha1(url));
        if (f.exists() && f.length() > 0) return new WebResourceResponse("image/webp", null, new FileInputStream(f));
        if (fotosSoloWifi && !enWifi()) return null;                 // con datos móviles no se bajan fotos nuevas
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(15000);
        if (c.getResponseCode() != 200) { c.disconnect(); return null; }
        String tipo = c.getContentType() == null ? "image/webp" : c.getContentType().split(";")[0];
        byte[] data = leer(c.getInputStream());
        c.disconnect();
        if (data.length > 0 && data.length < 2_000_000) {
            File tmp = new File(carpetaFotos(), f.getName() + ".tmp");
            FileOutputStream o = new FileOutputStream(tmp);
            o.write(data); o.close();
            tmp.renameTo(f);
        }
        return new WebResourceResponse(tipo, null, new ByteArrayInputStream(data));
    }

    static String sha1(String s) throws Exception {
        byte[] h = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
        StringBuilder b = new StringBuilder();
        for (byte x : h) b.append(String.format("%02x", x));
        return b.toString();
    }

    boolean enWifi() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        if (Build.VERSION.SDK_INT >= 23) {
            Network n = cm.getActiveNetwork();
            NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
            return nc != null && (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        }
        NetworkInfo ni = cm.getActiveNetworkInfo();
        return ni != null && ni.isConnected() && ni.getType() == ConnectivityManager.TYPE_WIFI;
    }

    /* ---------------- actualización automática ---------------- */
    void buscarActualizacion() {
        red.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(UPDATE_URL + "?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(6000); c.setReadTimeout(15000);
                c.setUseCaches(false);
                if (c.getResponseCode() != 200) { c.disconnect(); return; }
                byte[] data = leer(c.getInputStream());
                c.disconnect();
                String nuevo = new String(data, "UTF-8");
                if (!nuevo.contains(MARCA) || data.length < 5000) return;
                byte[] actual = paginaActual();
                if (compararVersion(version(nuevo), version(new String(actual, "UTF-8"))) <= 0) return;
                File tmp = new File(getFilesDir(), "mozos.html.tmp");
                FileOutputStream o = new FileOutputStream(tmp);
                o.write(data); o.close();
                if (tmp.renameTo(new File(getFilesDir(), "mozos.html")))
                    ui.post(() -> web.evaluateJavascript("window.onNuevaVersion&&window.onNuevaVersion()", null));
            } catch (Exception e) { /* sin internet: se usa la versión guardada */ }
        });
    }

    void js(final String code) { ui.post(() -> { if (web != null) web.evaluateJavascript(code, null); }); }

    static String q(String s) { return JSONObject.quote(s == null ? "" : s); }

    /* ---------------- puente con la página ---------------- */
    class Puente {
        /** envía bytes ESC/POS a una impresora de red; responde con window.__nativeCb(id, ok, error) */
        @JavascriptInterface
        public void imprimirAsync(final String id, final String ip, final int puerto, final String b64, final int timeout) {
            impresora.execute(() -> {
                String err = "";
                boolean ok = false;
                Socket so = new Socket();
                try {
                    byte[] data = Base64.decode(b64, Base64.DEFAULT);
                    so.connect(new InetSocketAddress(ip, puerto > 0 ? puerto : 9100), timeout > 0 ? timeout : 3500);
                    so.setSoTimeout(5000);
                    OutputStream o = so.getOutputStream();
                    o.write(data);
                    o.flush();
                    ok = true;
                } catch (Exception e) {
                    err = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
                } finally {
                    try { so.close(); } catch (Exception e) { /* nada */ }
                }
                js("window.__nativeCb&&window.__nativeCb(" + q(id) + "," + ok + "," + q(err) + ")");
            });
        }

        @JavascriptInterface
        public void vibrar(int ms) {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null) return;
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(Math.max(10, ms), VibrationEffect.DEFAULT_AMPLITUDE));
            else v.vibrate(Math.max(10, ms));
        }

        @JavascriptInterface
        public void limpiarCache() {
            File[] fs = carpetaFotos().listFiles();
            if (fs != null) for (File f : fs) f.delete();
            ui.post(() -> web.clearCache(true));
        }

        @JavascriptInterface
        public void config(String json) {
            try { fotosSoloWifi = new JSONObject(json).optBoolean("fotosSoloWifi", true); } catch (Exception e) { /* nada */ }
        }

        @JavascriptInterface
        public String info() {
            try {
                return new JSONObject().put("apk", "1.2.0").put("wifi", enWifi()).put("android", Build.VERSION.SDK_INT).toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public void buscarVersion() { buscarActualizacion(); }

        @JavascriptInterface
        public void hablar(String t) { try { if (tts != null) tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "h" + System.currentTimeMillis()); } catch (Exception e) { /* nada */ } }

        /** sonido corto: yape / caja / cocina */
        @JavascriptInterface
        public void sonido(String tipo) {
            ui.post(() -> {
                try {
                    ToneGenerator t = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
                    t.startTone("cocina".equals(tipo) ? ToneGenerator.TONE_CDMA_LOW_PBX_L : "caja".equals(tipo) ? ToneGenerator.TONE_CDMA_HIGH_PBX_L : ToneGenerator.TONE_PROP_BEEP2, 600);
                    ui.postDelayed(t::release, 900);
                } catch (Exception e) { /* nada */ }
            });
        }

        /** alarma que no para (agudo = caja, grave = cocina) con vibración fuerte, aunque el celular esté en silencio */
        @JavascriptInterface
        public void alarma(final String tipo) {
            ui.post(() -> {
                pararTono();
                try { tono = new ToneGenerator(AudioManager.STREAM_ALARM, 100); } catch (Exception e) { tono = null; }
                final int t = "cocina".equals(tipo) ? ToneGenerator.TONE_CDMA_LOW_PBX_L : ToneGenerator.TONE_CDMA_HIGH_PBX_L;
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                long[] patron = {0, 700, 300, 700, 300, 700, 800};
                if (v != null) {
                    if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(patron, 0)); else v.vibrate(patron, 0);
                }
                alarmaLoop = new Runnable() { public void run() { try { if (tono != null) tono.startTone(t, 1000); } catch (Exception e) { /* nada */ } ui.postDelayed(this, 1600); } };
                ui.post(alarmaLoop);
            });
        }

        @JavascriptInterface
        public void pararAlarma() { ui.post(MainActivity.this::pararTono); }

        @JavascriptInterface
        public void iniciarAvisos(String cfg) { try { AvisosService.iniciar(MainActivity.this, cfg); } catch (Exception e) { /* nada */ } }

        @JavascriptInterface
        public void detenerAvisos() { AvisosService.detener(MainActivity.this); }

        /** pide no dormir la app (para que suene con la pantalla apagada) */
        @JavascriptInterface
        public void pedirSegundoPlano() {
            ui.post(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= 23) startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception e2) { /* nada */ }
                }
            });
        }
    }
}
