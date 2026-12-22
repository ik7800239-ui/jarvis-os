package com.israil.jarvisos;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.View;

import org.json.JSONObject;

/**
 * Custom Canvas view drawing the Animated Arc-Reactor Orb or Goku / Neko Floating Pet.
 */
public class PetOrbView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path hairPath = new Path();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final PowerManager pm;
    private float phase = 0f;
    private String petId = "goku";
    private int mainColor = Color.parseColor("#f97316");
    private int auraColor = Color.parseColor("#facc15");
    private String hairStyle = "spiky";
    private boolean running = false;
    private RadialGradient cachedAuraGrad = null;
    private float cachedAuraR = -1f;
    private int cachedAuraCol = 0;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (pm == null || pm.isInteractive()) {
                phase += 0.25f;
                invalidate();
            }
            handler.postDelayed(this, 180);
        }
    };

    public PetOrbView(Context ctx) {
        super(ctx);
        this.pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
    }

    public void applyPetJson(String rawJson) {
        try {
            JSONObject o = new JSONObject(rawJson);
            petId = o.optString("id", "goku");
            hairStyle = o.optString("hair", "spiky");
            mainColor = Color.parseColor(o.optString("color", "#f97316"));
            auraColor = Color.parseColor(o.optString("aura", "#facc15"));
        } catch (Exception ignored) {}
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        running = true;
        handler.post(ticker);
    }

    @Override
    protected void onDetachedFromWindow() {
        running = false;
        handler.removeCallbacks(ticker);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f + (float) Math.sin(phase) * 4f;
        float r = Math.min(w, h) * 0.42f;

        // Glowing Aura (cached shader avoids per-frame allocation overhead)
        float auraR = r * 1.1f;
        if (cachedAuraGrad == null || Math.abs(cachedAuraR - auraR) > 0.5f || cachedAuraCol != auraColor) {
            int auraAlpha = Color.argb(120, Color.red(auraColor), Color.green(auraColor), Color.blue(auraColor));
            cachedAuraGrad = new RadialGradient(0, 0, auraR, auraAlpha, Color.TRANSPARENT, Shader.TileMode.CLAMP);
            cachedAuraR = auraR;
            cachedAuraCol = auraColor;
        }
        c.save();
        c.translate(cx, cy);
        paint.setShader(cachedAuraGrad);
        c.drawCircle(0, 0, auraR, paint);
        paint.setShader(null);
        c.restore();

        if ("mist".equals(hairStyle) || "mist".equals(petId)) {
            // Cute floating Mist Ghost companion
            paint.setColor(Color.parseColor("#E2E8F0"));
            c.drawCircle(cx, cy - r * 0.1f, r * 0.56f, paint);
            c.drawRect(cx - r * 0.56f, cy - r * 0.1f, cx + r * 0.56f, cy + r * 0.52f, paint);
            for (int i = -1; i <= 1; i++) {
                c.drawCircle(cx + i * r * 0.36f, cy + r * 0.52f, r * 0.2f, paint);
            }
            paint.setColor(Color.parseColor("#0F172A"));
            c.drawCircle(cx - r * 0.18f, cy - r * 0.1f, r * 0.08f, paint);
            c.drawCircle(cx + r * 0.18f, cy - r * 0.1f, r * 0.08f, paint);
            paint.setColor(Color.parseColor("#F9A8D4"));
            c.drawCircle(cx - r * 0.28f, cy + r * 0.05f, r * 0.07f, paint);
            c.drawCircle(cx + r * 0.28f, cy + r * 0.05f, r * 0.07f, paint);
        } else if ("spiky".equals(hairStyle)) {
            // Spiky Saiyan silhouette (Goku / Ultra Instinct)
            paint.setColor("goku".equals(petId) ? Color.parseColor("#111827") : mainColor);
            hairPath.rewind();
            hairPath.moveTo(cx - r * 0.6f, cy - r * 0.1f);
            hairPath.lineTo(cx - r * 0.85f, cy - r * 0.65f);
            hairPath.lineTo(cx - r * 0.35f, cy - r * 0.45f);
            hairPath.lineTo(cx, cy - r * 0.95f);
            hairPath.lineTo(cx + r * 0.35f, cy - r * 0.45f);
            hairPath.lineTo(cx + r * 0.85f, cy - r * 0.65f);
            hairPath.lineTo(cx + r * 0.6f, cy - r * 0.1f);
            hairPath.close();
            c.drawPath(hairPath, paint);

            // Body & Face
            paint.setColor(mainColor);
            c.drawOval(cx - r * 0.5f, cy + r * 0.1f, cx + r * 0.5f, cy + r * 0.8f, paint);
            paint.setColor(Color.parseColor("#fde68a"));
            c.drawCircle(cx, cy - r * 0.08f, r * 0.42f, paint);
            paint.setColor(Color.parseColor("#0f172a"));
            c.drawCircle(cx - r * 0.15f, cy - r * 0.12f, r * 0.07f, paint);
            c.drawCircle(cx + r * 0.15f, cy - r * 0.12f, r * 0.07f, paint);
        } else {
            // Neon Arc-Reactor Core Orb
            paint.setColor(Color.parseColor("#081326"));
            c.drawCircle(cx, cy, r * 0.78f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4f);
            paint.setColor(mainColor);
            c.drawCircle(cx, cy, r * 0.78f, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(auraColor);
            c.drawCircle(cx, cy, r * 0.42f, paint);
        }
    }
}
