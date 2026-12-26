package com.blue3dge.omc;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Descrição de um ajuste. A tela do celular e a do PC são geradas a partir desta lista. */
final class Control {
    final String key, label, group, type;
    String def = "";
    String unit = "";
    /** Só mostrar quando outro ajuste tiver certo valor: "chave=a|b" ou "chave!=a". */
    String dep = "";
    double min, max, step;
    final List<String[]> options = new ArrayList<>();

    private Control(String group, String key, String label, String type) {
        this.group = group;
        this.key = key;
        this.label = label;
        this.type = type;
    }

    static Control range(String g, String k, String l, double min, double max, double step, double def, String unit) {
        Control c = new Control(g, k, l, "range");
        c.min = min;
        c.max = max;
        c.step = step;
        c.def = fmt(def);
        c.unit = unit;
        return c;
    }

    static Control choice(String g, String k, String l, String def, String... valueLabelPairs) {
        Control c = new Control(g, k, l, "choice");
        c.def = def;
        for (int i = 0; i + 1 < valueLabelPairs.length; i += 2) c.opt(valueLabelPairs[i], valueLabelPairs[i + 1]);
        return c;
    }

    static Control toggle(String g, String k, String l, boolean def) {
        Control c = new Control(g, k, l, "toggle");
        c.def = def ? "1" : "0";
        return c;
    }

    /** type: text, color, image ou button. */
    static Control of(String g, String k, String l, String type, String def) {
        Control c = new Control(g, k, l, type);
        c.def = def;
        return c;
    }

    Control dep(String d) {
        dep = d;
        return this;
    }

    void opt(String value, String label) {
        options.add(new String[]{value, label});
    }

    /** Devolve um valor sempre válido para este ajuste, qualquer que seja a entrada. */
    String sanitize(String v) {
        if (v == null) return def;
        switch (type) {
            case "range":
                try {
                    double d = Double.parseDouble(v);
                    if (Double.isNaN(d)) return def;
                    return fmt(Math.max(min, Math.min(max, d)));
                } catch (NumberFormatException e) {
                    return def;
                }
            case "choice":
                for (String[] o : options) if (o[0].equals(v)) return v;
                return def;
            case "toggle":
                return v.equals("1") || v.equals("true") ? "1" : "0";
            case "color":
                return v.matches("#[0-9a-fA-F]{6}") ? v : def;
            case "text":
                return v.length() > 120 ? v.substring(0, 120) : v;
            default:
                return v;
        }
    }

    static String fmt(double d) {
        d = Math.round(d * 1000) / 1000.0;
        return d == Math.rint(d) ? Long.toString((long) d) : Double.toString(d);
    }

    JSONObject json(String value) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("key", key).put("label", label).put("group", group).put("type", type);
        o.put("def", def).put("unit", unit).put("dep", dep).put("value", value);
        if (type.equals("range")) o.put("min", min).put("max", max).put("step", step);
        if (type.equals("choice")) {
            JSONArray a = new JSONArray();
            for (String[] p : options) a.put(new JSONArray().put(p[0]).put(p[1]));
            o.put("options", a);
        }
        return o;
    }
}
