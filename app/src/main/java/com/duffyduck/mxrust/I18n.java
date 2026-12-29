package com.duffyduck.mxrust;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;

/**
 * UI language: English (default), Persian, Arabic, Russian.
 * Persisted in SharedPreferences; RTL for Persian/Arabic, LTR otherwise.
 */
public final class I18n {
    public static final int EN = 0, FA = 1, AR = 2, RU = 3;
    public static int lang = EN;

    private I18n() {}

    public static void load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("mxrust", Context.MODE_PRIVATE);
        lang = sp.getInt("ui_lang", EN);
        if (lang < EN || lang > RU) lang = EN;
    }

    public static void set(Context ctx, int newLang) {
        lang = newLang;
        ctx.getSharedPreferences("mxrust", Context.MODE_PRIVATE)
                .edit().putInt("ui_lang", newLang).apply();
    }

    public static boolean isRtl() {
        return lang == FA || lang == AR;
    }

    public static int layoutDirection() {
        return isRtl() ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR;
    }

    /** Pick the string for the current language. */
    public static String t(String fa, String en, String ru, String ar) {
        switch (lang) {
            case FA: return fa;
            case RU: return ru;
            case AR: return ar;
            default: return en;
        }
    }

    /** Digits in the current language's script (Persian/Arabic-Indic/Latin). */
    public static String digits(Object o) {
        String s = String.valueOf(o);
        if (lang != FA && lang != AR) return s;
        char zero = lang == FA ? '۰' : '٠';
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c >= '0' && c <= '9') b.append((char) (zero + (c - '0')));
            else b.append(c);
        }
        return b.toString();
    }
}
