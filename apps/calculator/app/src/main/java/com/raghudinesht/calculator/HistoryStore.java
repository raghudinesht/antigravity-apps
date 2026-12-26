package com.raghudinesht.calculator;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Lightweight persistent calculation history backed by SharedPreferences.
 */
public final class HistoryStore {

    public static final class Entry {
        public final String expression;
        public final String result;

        public Entry(String expression, String result) {
            this.expression = expression;
            this.result = result;
        }
    }

    private static final String PREFS_NAME = "calculator_history";
    private static final String KEY_ENTRIES = "entries";
    private static final int MAX_ENTRIES = 50;

    private final SharedPreferences prefs;

    public HistoryStore(Context context) {
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public List<Entry> getAll() {
        List<Entry> list = new ArrayList<>();
        String raw = prefs.getString(KEY_ENTRIES, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj != null) {
                    String expr = obj.optString("e", "");
                    String res = obj.optString("r", "");
                    if (!expr.isEmpty() && !res.isEmpty()) {
                        list.add(new Entry(expr, res));
                    }
                }
            }
        } catch (JSONException ignored) {
            // Return empty list if stored value is corrupted.
        }
        return list;
    }

    public void add(String expression, String result) {
        if (expression == null || expression.trim().isEmpty()
                || result == null || result.trim().isEmpty()) {
            return;
        }
        List<Entry> entries = getAll();
        // Avoid consecutive duplicate entries.
        if (!entries.isEmpty()) {
            Entry first = entries.get(0);
            if (first.expression.equals(expression) && first.result.equals(result)) {
                return;
            }
        }
        entries.add(0, new Entry(expression, result));
        while (entries.size() > MAX_ENTRIES) {
            entries.remove(entries.size() - 1);
        }
        save(entries);
    }

    public void clear() {
        prefs.edit().remove(KEY_ENTRIES).apply();
    }

    private void save(List<Entry> entries) {
        JSONArray arr = new JSONArray();
        for (Entry e : entries) {
            JSONObject obj = new JSONObject();
            try {
                obj.put("e", e.expression);
                obj.put("r", e.result);
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        prefs.edit().putString(KEY_ENTRIES, arr.toString()).apply();
    }
}
