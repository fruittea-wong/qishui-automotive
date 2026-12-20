package org.qishuicar;

import android.content.Context;

/**
 * Eight built-in color themes (zero bitmaps, zero extra memory).
 */
final class Theme {
    final String id;
    final String name;
    final int bg;
    final int panel;
    final int border;
    final int raised;
    final int raisedBorder;
    final int trough;
    final int input;
    final int text;
    final int muted;
    final int accent;
    final int accentText;
    final int accentSoft;
    final int accentBorder;
    final int lyric;
    final int dangerBg;
    final int dangerBorder;
    final int dangerText;
    final int divider;
    final int rippleLight;
    final boolean light;

    private Theme(String id, String name, int bg, int panel, int border, int raised, int raisedBorder,
                  int trough, int input, int text, int muted, int accent, int accentText,
                  int accentSoft, int accentBorder, int lyric,
                  int dangerBg, int dangerBorder, int dangerText,
                  int divider, int rippleLight, boolean light) {
        this.id = id;
        this.name = name;
        this.bg = bg;
        this.panel = panel;
        this.border = border;
        this.raised = raised;
        this.raisedBorder = raisedBorder;
        this.trough = trough;
        this.input = input;
        this.text = text;
        this.muted = muted;
        this.accent = accent;
        this.accentText = accentText;
        this.accentSoft = accentSoft;
        this.accentBorder = accentBorder;
        this.lyric = lyric;
        this.dangerBg = dangerBg;
        this.dangerBorder = dangerBorder;
        this.dangerText = dangerText;
        this.divider = divider;
        this.rippleLight = rippleLight;
        this.light = light;
    }

    static final Theme[] ALL = {
            // 1. Classic Qishui dark charcoal + neon lime (default)
            new Theme("soda", "汽水黑绿",
                    0xff101317, 0xff181c22, 0xff272e37, 0xff222830, 0xff353f4b,
                    0xff12161b, 0xff13171c, 0xfff3f5f1, 0xff95a0a8,
                    0xffd6f878, 0xff101317, 0xff25301a, 0xff4b632d, 0xffc6d6b0,
                    0xff2c1d20, 0xff5a3239, 0xfff49c9c, 0x16ffffff, 0x26ffffff, false),
            // 2. Deep ocean navy + sky cyan
            new Theme("ocean", "深海幽蓝",
                    0xff0b121e, 0xff131d2e, 0xff22324a, 0xff1a283d, 0xff2d4363,
                    0xff0e1726, 0xff0f1929, 0xfff0f5fa, 0xff8ea2b8,
                    0xff5ed3ff, 0xff0b121e, 0xff152d3f, 0xff2b6485, 0xffaedcf2,
                    0xff2c1b24, 0xff5a3140, 0xfff49ca8, 0x18ffffff, 0x26ffffff, false),
            // 3. Midnight violet + lavender
            new Theme("violet", "暗夜紫韵",
                    0xff12101c, 0xff1b1829, 0xff2e2945, 0xff252138, 0xff3c355c,
                    0xff151221, 0xff161324, 0xfff4f2fa, 0xff9e97b5,
                    0xffc3a6ff, 0xff12101c, 0xff2a2242, 0xff564485, 0xffd5c6f5,
                    0xff2e1c26, 0xff5c3345, 0xfff59eb0, 0x18ffffff, 0x26ffffff, false),
            // 4. Warm espresso + gold
            new Theme("amber", "暖棕黑金",
                    0xff15110d, 0xff201a14, 0xff362c22, 0xff2b231b, 0xff45382b,
                    0xff191410, 0xff1b1611, 0xfff7f2eb, 0xffad9e8e,
                    0xfff4c36a, 0xff15110d, 0xff362a17, 0xff6b5229, 0xffe8d1a7,
                    0xff301d1c, 0xff613634, 0xfff5a29c, 0x18ffffff, 0x26ffffff, false),
            // 5. Deep pine + aurora mint
            new Theme("aurora", "极光青绿",
                    0xff0b1614, 0xff13221f, 0xff213a35, 0xff1a2f2b, 0xff2b4c46,
                    0xff0e1b18, 0xff0f1d1a, 0xffeef7f4, 0xff8aa69f,
                    0xff59e6c1, 0xff0b1614, 0xff14332c, 0xff2a6b5c, 0xffa8e6d5,
                    0xff2c1c20, 0xff5a333b, 0xfff49ca6, 0x18ffffff, 0x26ffffff, false),
            // 6. Matte carbon + ember orange
            new Theme("ember", "炭黑炽橙",
                    0xff16110f, 0xff211a17, 0xff382b26, 0xff2c231f, 0xff473832,
                    0xff1a1412, 0xff1c1614, 0xfff7f2f0, 0xffab9b94,
                    0xffff8f5c, 0xff16110f, 0xff3b2319, 0xff75432e, 0xfff2bfa8,
                    0xff331c1e, 0xff663338, 0xfff79ea4, 0x18ffffff, 0x26ffffff, false),
            // 7. Motorsport dark + crimson rose
            new Theme("crimson", "绯红运动",
                    0xff150f12, 0xff20171c, 0xff36262f, 0xff2b1f26, 0xff47333e,
                    0xff191216, 0xff1b1318, 0xfff7f0f3, 0xffaa96a0,
                    0xffff6e87, 0xff150f12, 0xff3b1c25, 0xff733245, 0xfff2b3bf,
                    0xff361b20, 0xff6b303b, 0xffffa6b2, 0x18ffffff, 0x26ffffff, false),
            // 8. Daytime glare-free light slate + emerald
            new Theme("daylight", "日间浅灰",
                    0xffedf1f5, 0xffffffff, 0xffd3dce4, 0xffe3e9ef, 0xffc5d1dc,
                    0xffe2e8ee, 0xfff6f8fa, 0xff151b21, 0xff5a6875,
                    0xff1b8a5a, 0xffffffff, 0xffdcf0e6, 0xff5bb38a, 0xff25694b,
                    0xfffceaea, 0xffe8b4b4, 0xffb83232, 0x1a000000, 0x1c000000, true)
    };

    private static final String PREF_THEME = "theme_id";

    static Theme current(Context context) {
        String id = Catalog.config(context).getString(PREF_THEME, ALL[0].id);
        for (Theme t : ALL) {
            if (t.id.equals(id)) return t;
        }
        return ALL[0];
    }

    static void save(Context context, String id) {
        Catalog.config(context).edit().putString(PREF_THEME, id).apply();
    }
}
