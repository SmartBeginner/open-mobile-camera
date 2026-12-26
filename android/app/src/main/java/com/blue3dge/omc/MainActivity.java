package com.blue3dge.omc;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Prévia e ajustes no celular. Os controles saem da mesma lista enviada ao PC. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, Engine.Ui, Server.Ui {
    private static final int ACCENT = 0xFFFFB454, INK = 0xFFF2EFE9, MUTED = 0xFFA8A49C, PANEL = 0xE61B1D22;
    private static final int PICK_IMAGE = 2;

    private Engine engine;
    private FrameLayout root, overlay;
    private LinearLayout panel, tabs, rows;
    private ScrollView scroll;
    private TextView status;
    private View black;
    private String group = Settings.CAM;
    private boolean open;
    private final Map<String, Runnable> updaters = new HashMap<>();
    private final Map<Control, View> rowViews = new HashMap<>();
    private String dragging = "";
    private AlertDialog approval;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        engine = Engine.get(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        build();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private GradientDrawable round(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        return g;
    }

    private void build() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        root.addView(sv, new FrameLayout.LayoutParams(-1, -1));
        gestures(sv);

        overlay = new FrameLayout(this);
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(12), dp(8), dp(8), dp(8));
        status = text("", 13, INK);
        status.setBackground(round(PANEL, 10));
        status.setPadding(dp(12), dp(8), dp(12), dp(8));
        status.setOnClickListener(v -> {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) return;
            // Depois de duas recusas o Android não pergunta mais: só pelas configurações.
            if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) askPermissions();
            else startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        });
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, -2, 1);
        sl.rightMargin = dp(8);
        top.addView(status, sl);
        top.addView(chip("Virar", v -> flip()));
        top.addView(chip("Apagar tela", v -> engine.set("dim", "1")));
        top.addView(chip("Sair", v -> {
            stopService(new Intent(this, StreamService.class));
            finishAndRemoveTask();
        }));
        overlay.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(round(PANEL, 14));
        tabs = new LinearLayout(this);
        tabs.setPadding(dp(6), dp(4), dp(6), dp(4));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(tabs);
        panel.addView(hs);
        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(dp(16), 0, dp(16), dp(12));
        scroll = new ScrollView(this);
        scroll.addView(rows);
        panel.addView(scroll);
        overlay.addView(panel);

        black = new View(this);
        black.setBackgroundColor(Color.BLACK);
        black.setVisibility(View.GONE);
        black.setContentDescription("Tela escurecida. Toque para voltar.");
        black.setOnClickListener(v -> engine.set("dim", "0"));
        root.addView(black, new FrameLayout.LayoutParams(-1, -1));

        root.setOnApplyWindowInsetsListener((v, in) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                overlay.setPadding(i.left, i.top, i.right, i.bottom);
            } else {
                overlay.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(),
                        in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            }
            return in;
        });
        setContentView(root);
        onSchema();
        layoutPanel();
    }

    private Button chip(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(INK);
        b.setBackground(round(PANEL, 10));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
        p.leftMargin = dp(4);
        b.setLayoutParams(p);
        b.setOnClickListener(l);
        return b;
    }

    private void layoutPanel() {
        boolean land = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        int h = getResources().getDisplayMetrics().heightPixels;
        FrameLayout.LayoutParams p = land
                ? new FrameLayout.LayoutParams(dp(360), -2, Gravity.END | Gravity.BOTTOM)
                : new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        p.setMargins(dp(8), dp(8), dp(8), dp(8));
        panel.setLayoutParams(p);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, land ? (int) (h * 0.55f) : (int) (h * 0.36f)));
        scroll.setVisibility(open ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        layoutPanel();
    }

    private void gestures(View v) {
        ScaleGestureDetector sg = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private String key;
            private float value;

            @Override
            public boolean onScaleBegin(ScaleGestureDetector d) {
                key = engine.settings.control("zoom") != null ? "zoom" : "dzoom";
                value = engine.settings.num(key);
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector d) {
                Control c = engine.settings.control(key);
                if (c == null) return false;
                value = (float) Math.max(c.min, Math.min(c.max, value * d.getScaleFactor()));
                engine.set(key, Float.toString(value));
                return true;
            }
        });
        GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                v.performClick();
                return true;
            }
        });
        v.setOnClickListener(x -> overlay.setVisibility(overlay.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        v.setOnTouchListener((x, e) -> {
            sg.onTouchEvent(e);
            if (!sg.isInProgress()) gd.onTouchEvent(e);
            return true;
        });
    }

    /** Alterna entre a primeira câmera traseira e a primeira frontal. */
    private void flip() {
        Control c = engine.settings.control("camera");
        if (c == null) return;
        String cur = engine.settings.get("camera"), curLabel = "";
        for (String[] o : c.options) if (o[0].equals(cur)) curLabel = o[1];
        boolean front = curLabel.startsWith("Frontal");
        for (String[] o : c.options) {
            if (o[1].startsWith("Frontal") != front) {
                engine.set("camera", o[0]);
                return;
            }
        }
    }

    // ---- Permissões e serviço ----

    @Override
    protected void onStart() {
        super.onStart();
        engine.setUi(this);
        engine.server.setUi(this);
        boolean camera = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        if (camera) startForegroundService(new Intent(this, StreamService.class));
        if (!asked) askPermissions();
        onSchema();
        onClientsChanged();
    }

    private boolean asked;

    private void askPermissions() {
        List<String> ask = new ArrayList<>();
        ask.add(Manifest.permission.CAMERA);
        ask.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) ask.add(Manifest.permission.POST_NOTIFICATIONS);
        ask.removeIf(p -> checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED);
        asked = true;
        if (!ask.isEmpty()) requestPermissions(ask.toArray(new String[0]), 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (p.length == 0) asked = false; // A janela foi interrompida, não recusada.
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startForegroundService(new Intent(this, StreamService.class));
        onClientsChanged();
    }

    @Override
    protected void onStop() {
        super.onStop();
        engine.setUi(null);
        engine.server.setUi(null);
        if (approval != null) approval.dismiss();
        approval = null;
    }

    // ---- Prévia ----

    @Override
    public void surfaceCreated(SurfaceHolder h) {
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
        engine.setPreview(h.getSurface(), w, ht);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        engine.clearPreview();
    }

    // ---- Avisos do motor ----

    @Override
    public void onClientsChanged() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.setText("Toque aqui para permitir o uso da câmera.");
            return;
        }
        String names = engine.server.clientNames();
        if (!names.isEmpty()) {
            status.setText("Transmitindo para " + names);
            status.setTextColor(ACCENT);
            return;
        }
        status.setTextColor(INK);
        List<String> a = Server.addresses();
        status.setText(a.isEmpty() ? "Sem Wi-Fi. Conecte o cabo USB." : "Wi-Fi: " + String.join(" ou ", a) + "\nou conecte o cabo USB");
    }

    @Override
    public void onApproval(Server.Approval a) {
        if (approval != null) approval.dismiss();
        approval = new AlertDialog.Builder(this)
                .setTitle("Permitir este PC?")
                .setMessage(a.name + " (" + a.address + ") quer ver a câmera e mudar os ajustes. Só será perguntado uma vez.")
                .setPositiveButton("Permitir", (d, w) -> a.answer(true))
                .setNegativeButton("Recusar", (d, w) -> a.answer(false))
                .setCancelable(false).show();
    }

    @Override
    public void onMessage(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    @Override
    public void onValue(String key, String value) {
        Runnable r = updaters.get(key);
        if (r != null && !key.equals(dragging)) r.run();
        for (Map.Entry<Control, View> e : rowViews.entrySet())
            e.getValue().setVisibility(shown(e.getKey()) ? View.VISIBLE : View.GONE);
        if (key.equals("dim")) dim(value.equals("1"));
    }

    private boolean shown(Control c) {
        for (int i = 0; c != null && i < 4; i++) {
            if (!engine.settings.visible(c)) return false;
            if (c.dep.isEmpty()) return true;
            c = engine.settings.control(c.dep.split("!?=")[0]);
        }
        return true;
    }

    private void dim(boolean on) {
        black.setVisibility(on ? View.VISIBLE : View.GONE);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = on ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
    }

    @Override
    public void onSchema() {
        dim(engine.settings.on("dim"));
        tabs.removeAllViews();
        LinkedHashSet<String> groups = new LinkedHashSet<>();
        for (Control c : engine.controls()) groups.add(c.group);
        for (String g : groups) {
            TextView t = text(g, 14, g.equals(group) && open ? ACCENT : INK);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setGravity(Gravity.CENTER);
            t.setMinHeight(dp(48));
            t.setPadding(dp(12), 0, dp(12), 0);
            t.setOnClickListener(v -> {
                open = !(open && g.equals(group));
                group = g;
                onSchema();
                scroll.scrollTo(0, 0);
            });
            tabs.addView(t);
        }
        rows.removeAllViews();
        updaters.clear();
        rowViews.clear();
        for (Control c : engine.controls()) {
            if (!c.group.equals(group)) continue;
            View r = row(c);
            rowViews.put(c, r);
            r.setVisibility(shown(c) ? View.VISIBLE : View.GONE);
            rows.addView(r);
        }
        scroll.setVisibility(open ? View.VISIBLE : View.GONE);
    }

    private View row(Control c) {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setMinimumHeight(dp(48));
        TextView name = text(c.label, 14, INK);
        LinearLayout.LayoutParams grow = new LinearLayout.LayoutParams(0, -2, 1);
        switch (c.type) {
            case "toggle": {
                Switch s = new Switch(this);
                s.setText(c.label);
                s.setTextColor(INK);
                s.setTextSize(14);
                s.setMinHeight(dp(48));
                updaters.put(c.key, () -> s.setChecked(engine.settings.on(c.key)));
                s.setChecked(engine.settings.on(c.key));
                s.setOnClickListener(v -> engine.set(c.key, s.isChecked() ? "1" : "0"));
                l.addView(s, new LinearLayout.LayoutParams(-1, -2));
                return l;
            }
            case "range": {
                l.setOrientation(LinearLayout.VERTICAL);
                l.setPadding(0, dp(8), 0, 0);
                LinearLayout head = new LinearLayout(this);
                TextView val = text("", 14, ACCENT);
                head.addView(name, grow);
                head.addView(val);
                head.setContentDescription(c.label + ". Toque para voltar ao padrão.");
                head.setOnClickListener(v -> engine.set(c.key, c.def));
                SeekBar bar = new SeekBar(this);
                int max = (int) Math.round((c.max - c.min) / c.step);
                bar.setMax(max);
                Runnable up = () -> {
                    float v = engine.settings.num(c.key);
                    bar.setProgress((int) Math.round((v - c.min) / c.step));
                    val.setText(Control.fmt(Math.round(v * 100) / 100.0) + " " + c.unit);
                };
                updaters.put(c.key, up);
                up.run();
                bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar s, int p, boolean user) {
                        if (!user) return;
                        double v = c.min + p * c.step;
                        val.setText(Control.fmt(Math.round(v * 100) / 100.0) + " " + c.unit);
                        engine.set(c.key, Control.fmt(v));
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar s) {
                        dragging = c.key;
                    }

                    @Override
                    public void onStopTrackingTouch(SeekBar s) {
                        dragging = "";
                    }
                });
                l.addView(head, new LinearLayout.LayoutParams(-1, -2));
                l.addView(bar, new LinearLayout.LayoutParams(-1, dp(40)));
                return l;
            }
            case "button":
            case "image": {
                Button b = chip(c.label, v -> {
                    if (c.type.equals("image")) pickImage();
                    else engine.set(c.key, "1");
                });
                b.setBackground(round(0xFF33363E, 10));
                l.addView(b);
                return l;
            }
            default: {
                TextView val = text("", 14, ACCENT);
                val.setGravity(Gravity.END);
                Runnable up = () -> val.setText(display(c));
                updaters.put(c.key, up);
                up.run();
                l.addView(name, grow);
                l.addView(val, new LinearLayout.LayoutParams(0, -2, 1.2f));
                l.setOnClickListener(v -> {
                    if (c.type.equals("choice")) choose(c);
                    else edit(c);
                });
                return l;
            }
        }
    }

    private String display(Control c) {
        String v = engine.settings.get(c.key);
        for (String[] o : c.options) if (o[0].equals(v)) return o[1];
        return v.isEmpty() ? "Tocar para escrever" : v;
    }

    private void choose(Control c) {
        String[] names = new String[c.options.size()];
        int sel = -1;
        for (int i = 0; i < names.length; i++) {
            names[i] = c.options.get(i)[1];
            if (c.options.get(i)[0].equals(engine.settings.get(c.key))) sel = i;
        }
        new AlertDialog.Builder(this).setTitle(c.label).setSingleChoiceItems(names, sel, (d, i) -> {
            engine.set(c.key, c.options.get(i)[0]);
            d.dismiss();
        }).setNegativeButton("Cancelar", null).show();
    }

    private void edit(Control c) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_TEXT);
        e.setText(engine.settings.get(c.key));
        if (c.type.equals("color")) e.setHint("#RRGGBB");
        new AlertDialog.Builder(this).setTitle(c.label).setView(e)
                .setPositiveButton("Aplicar", (d, w) -> engine.set(c.key, e.getText().toString().trim()))
                .setNegativeButton("Cancelar", null).show();
    }

    private void pickImage() {
        startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), PICK_IMAGE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK_IMAGE || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) return;
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] b = new byte[65536];
                for (int n; (n = in.read(b)) > 0; ) {
                    o.write(b, 0, n);
                    if (o.size() > 40 << 20) throw new IOException("imagem grande demais");
                }
                engine.saveBackground(o.toByteArray());
            } catch (IOException | SecurityException e) {
                runOnUiThread(() -> onMessage("Não foi possível abrir a imagem."));
            }
        }).start();
    }
}
