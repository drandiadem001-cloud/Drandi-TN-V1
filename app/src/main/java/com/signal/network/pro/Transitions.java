package com.signal.network.pro;

import android.app.Activity;

/** Smooth slide+fade between screens. Resources are looked up by name so no R class is needed. */
public final class Transitions {
    private Transitions() {}

    private static int anim(Activity a, String name) {
        try { return a.getResources().getIdentifier(name, "anim", a.getPackageName()); }
        catch (Throwable t) { return 0; }
    }

    /** Call right after startActivity/startActivityForResult when going deeper. */
    public static void forward(Activity a) {
        int in = anim(a, "page_in_forward"), out = anim(a, "page_out_forward");
        try { if (in != 0 && out != 0) a.overridePendingTransition(in, out); } catch (Throwable ignored) {}
    }

    /** Call right after finish() when going back. */
    public static void back(Activity a) {
        int in = anim(a, "page_in_back"), out = anim(a, "page_out_back");
        try { if (in != 0 && out != 0) a.overridePendingTransition(in, out); } catch (Throwable ignored) {}
    }
}
