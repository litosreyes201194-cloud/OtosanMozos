package pe.otosan.mozos;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Servicio que sigue escuchando con la app en segundo plano o la pantalla apagada:
 *  - llamados de caja / cocina para ESTE mozo → alarma que no para hasta abrir la app
 *  - Yapes que llegan al número del local → notificación + voz
 * Si la app está en pantalla, la propia app muestra los avisos (aquí no se repiten).
 */
public class AvisosService extends Service {
    static final String CH_SERV = "servicio", CH_LLAM = "llamados_v1", CH_YAPE = "yape_v1";
    static final int ID_SERV = 1, ID_LLAM = 2;
    ScheduledExecutorService loop;
    PowerManager.WakeLock wake;
    TextToSpeech tts;
    long ultYape = -1;
    final Set<String> vistos = new HashSet<>();
    int idYape = 100;

    @Override public IBinder onBind(Intent i) { return null; }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("avisos", MODE_PRIVATE); }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getStringExtra("cfg") != null) prefs(this).edit().putString("cfg", intent.getStringExtra("cfg")).apply();
        crearCanales();
        startForeground(ID_SERV, base(CH_SERV, "Otosan Mozos activo", "Escuchando llamados de caja y Yapes", false).build());
        if (wake == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) { wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "otosan:avisos"); wake.acquire(); }
        }
        if (tts == null) tts = new TextToSpeech(this, s -> { if (s == TextToSpeech.SUCCESS) tts.setLanguage(new Locale("es", "PE")); });
        if (loop == null) {
            loop = Executors.newSingleThreadScheduledExecutor();
            loop.scheduleWithFixedDelay(this::revisar, 2, 4, TimeUnit.SECONDS);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (loop != null) loop.shutdownNow();
        if (wake != null && wake.isHeld()) wake.release();
        if (tts != null) tts.shutdown();
        super.onDestroy();
    }

    void crearCanales() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel s = new NotificationChannel(CH_SERV, "Servicio activo", NotificationManager.IMPORTANCE_MIN);
        nm.createNotificationChannel(s);
        NotificationChannel l = new NotificationChannel(CH_LLAM, "Llamados de caja y cocina", NotificationManager.IMPORTANCE_HIGH);
        l.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        l.enableVibration(true); l.setVibrationPattern(new long[]{0, 700, 300, 700, 300, 700});
        l.setBypassDnd(true); l.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(l);
        NotificationChannel y = new NotificationChannel(CH_YAPE, "Yapes recibidos", NotificationManager.IMPORTANCE_HIGH);
        y.enableVibration(true); y.setVibrationPattern(new long[]{0, 300, 150, 300});
        nm.createNotificationChannel(y);
    }

    @SuppressWarnings("deprecation")
    Notification.Builder base(String canal, String titulo, String texto, boolean alto) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, canal) : new Notification.Builder(this);
        Intent abrir = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, abrir, PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        b.setSmallIcon(R.drawable.ic_stat).setContentTitle(titulo).setContentText(texto).setContentIntent(pi).setAutoCancel(alto)
         .setStyle(new Notification.BigTextStyle().bigText(texto));
        if (alto) {
            b.setPriority(Notification.PRIORITY_MAX).setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC);
            if (Build.VERSION.SDK_INT < 26) { b.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)); b.setVibrate(new long[]{0, 700, 300, 700}); }
        } else b.setPriority(Notification.PRIORITY_MIN).setOngoing(true);
        return b;
    }

    void revisar() {
        try {
            JSONObject cfg = new JSONObject(prefs(this).getString("cfg", "{}"));
            String url = cfg.optString("url"), key = cfg.optString("key"), token = cfg.optString("token"), mozo = cfg.optString("mozo");
            if (url.isEmpty() || token.isEmpty() || mozo.isEmpty()) return;
            JSONObject body = new JSONObject().put("p_token", token).put("p_mozo", mozo).put("p_yape_desde", ultYape < 0 ? 2000000000000L : ultYape).put("p_eventos", new JSONArray());
            JSONObject r = new JSONObject(post(url + "/rest/v1/rpc/mozo_poll", key, body.toString()));
            if (ultYape < 0) { ultYape = r.optLong("yape_ult", 0); return; }
            boolean enPantalla = MainActivity.visible;
            JSONArray ys = r.optJSONArray("yapes");
            if (ys != null) for (int i = 0; i < ys.length(); i++) {
                JSONObject y = ys.getJSONObject(i);
                long id = y.optLong("id");
                if (id <= ultYape) continue;
                ultYape = id;
                if (!enPantalla && cfg.optBoolean("yapes", true)) avisarYape(y);
            }
            JSONArray ll = r.optJSONArray("llamados");
            if (ll != null) for (int i = 0; i < ll.length(); i++) {
                JSONObject l = ll.getJSONObject(i);
                String k = l.optString("id") + "|" + l.optString("snooze_hasta");
                if (vistos.contains(k)) continue;
                if (enPantalla) { vistos.add(k); continue; }       // la app ya lo muestra en pantalla completa
                vistos.add(k);
                avisarLlamado(l);
            }
            JSONArray qr = new JSONArray(post(url + "/rest/v1/rpc/qr_pendientes", key, new JSONObject().put("p_token", token).toString()));
            for (int i = 0; i < qr.length(); i++) {
                JSONObject q = qr.getJSONObject(i);
                String k = "qr|" + q.optString("id");
                if (vistos.contains(k)) continue;
                vistos.add(k);
                if (enPantalla) continue;
                ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(idYape++, base(CH_LLAM, "📲 Pedido por QR · Mesa " + q.optString("mesa"), "Revísalo y confírmalo antes de que vaya a cocina", true).build());
                hablar("Pedido por QR en la mesa " + q.optString("mesa"));
            }
        } catch (Exception e) { /* sin señal: se reintenta en 4 s */ }
    }

    void avisarYape(JSONObject y) {
        String monto = String.format(Locale.US, "%.2f", y.optDouble("monto"));
        String nombre = nombreYape(y);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(idYape++, base(CH_YAPE, "💜 Yape recibido S/ " + monto, "De " + nombre, true).build());
        hablar("Se yapeó " + montoVoz(y.optDouble("monto")) + " por " + nombre);
    }

    void avisarLlamado(JSONObject l) {
        boolean cocina = "cocina".equals(l.optString("de")), mesa = "mesa".equals(l.optString("de"));
        String titulo = mesa ? "¡LA MESA " + l.optString("mesa") + " TE LLAMA!" : "¡" + (cocina ? "COCINA" : "CAJA") + " TE ESTÁ LLAMANDO!";
        String texto = l.optString("motivo") + (l.optString("mesa").isEmpty() ? "" : " · " + l.optString("mesa")) + " — abre la app para responder";
        Notification.Builder b = base(CH_LLAM, titulo, texto, true);
        Intent abrir = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent full = PendingIntent.getActivity(this, 1, abrir, PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        b.setFullScreenIntent(full, true);
        Notification n = b.build();
        n.flags |= Notification.FLAG_INSISTENT;          // suena una y otra vez hasta que el mozo la abra
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(ID_LLAM, n);
        hablar(titulo + " " + l.optString("motivo"));
    }

    void hablar(String t) { try { if (tts != null) tts.speak(t, TextToSpeech.QUEUE_ADD, null, "y" + System.currentTimeMillis()); } catch (Exception e) { /* nada */ } }

    static String montoVoz(double m) {
        long e = (long) Math.floor(m); long c = Math.round((m - e) * 100);
        return e + " soles" + (c > 0 ? " con " + c : "");
    }

    static String nombreYape(JSONObject y) {
        String n = y.optString("nombre", "").trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([A-ZÁÉÍÓÚÑ][\\wÁÉÍÓÚÑáéíóúñ.*]*(?:\\s+[A-ZÁÉÍÓÚÑ][\\wÁÉÍÓÚÑáéíóúñ.*]*){0,3})\\s+te\\s+(?:envi[oó]|yape[oó]|pag[oó])").matcher(y.optString("texto", ""));
        if (m.find()) n = m.group(1);
        return n.isEmpty() || "null".equals(n) ? "un cliente" : n;
    }

    static String post(String url, String key, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6000); c.setReadTimeout(8000);
        c.setRequestMethod("POST"); c.setDoOutput(true);
        c.setRequestProperty("apikey", key); c.setRequestProperty("Authorization", "Bearer " + key); c.setRequestProperty("Content-Type", "application/json");
        OutputStream o = c.getOutputStream(); o.write(body.getBytes("UTF-8")); o.close();
        InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n;
        while (in != null && (n = in.read(buf)) > 0) b.write(buf, 0, n);
        if (in != null) in.close();
        c.disconnect();
        if (c.getResponseCode() >= 400) throw new Exception(b.toString("UTF-8"));
        return b.toString("UTF-8");
    }

    static void iniciar(Context ctx, String cfg) {
        Intent i = new Intent(ctx, AvisosService.class).putExtra("cfg", cfg);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
    }

    static void detener(Context ctx) { ctx.stopService(new Intent(ctx, AvisosService.class)); }
}
