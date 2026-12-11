package com.signal.network.pro.overlay;

import android.os.Build;
import android.view.AttachedSurfaceControl;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * AntiCaptureHelper — keeps floating overlay windows visible and touchable on screen
 * while excluding their SurfaceControl layers from screenshots and screen recordings
 * via SurfaceControl.Transaction#setSkipScreenshot (Android 10 / API 29+).
 */
public final class AntiCaptureHelper {

    private static Method metaGetDeclaredMethod;
    private static Method metaGetDeclaredField;

    static {
        try {
            metaGetDeclaredMethod = Class.class.getDeclaredMethod(
                    "getDeclaredMethod", String.class, Class[].class);
            metaGetDeclaredMethod.setAccessible(true);
        } catch (Throwable ignored) {}
        try {
            metaGetDeclaredField = Class.class.getDeclaredMethod(
                    "getDeclaredField", String.class);
            metaGetDeclaredField.setAccessible(true);
        } catch (Throwable ignored) {}
    }

    private AntiCaptureHelper() {}

    public static void apply(final View view, final boolean skipScreenshot) {
        if (view == null) return;
        if (Build.VERSION.SDK_INT < 29) return;
        view.post(new Runnable() {
            @Override
            public void run() {
                applyInternal(view, skipScreenshot);
            }
        });
    }

    private static void applyInternal(View view, boolean skipScreenshot) {
        if (view == null || Build.VERSION.SDK_INT < 29) return;
        if (Build.VERSION.SDK_INT >= 19 && !view.isAttachedToWindow()) return;

        Object surfaceControl = null;

        // Path 1: ViewRootImpl -> getSurfaceControl() / mSurfaceControl
        try {
            Method mGetViewRootImpl = getHiddenMethod(View.class, "getViewRootImpl");
            Object viewRootImpl = mGetViewRootImpl != null ? mGetViewRootImpl.invoke(view) : null;
            if (viewRootImpl != null) {
                Method mGetSc = getHiddenMethod(viewRootImpl.getClass(), "getSurfaceControl");
                if (mGetSc != null) {
                    surfaceControl = mGetSc.invoke(viewRootImpl);
                }
                if (surfaceControl == null) {
                    Field fSc = getHiddenField(viewRootImpl.getClass(), "mSurfaceControl");
                    if (fSc != null) {
                        surfaceControl = fSc.get(viewRootImpl);
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Path 2 (Android 12 / API 31+): view.getRootSurfaceControl() -> getSurfaceControl() / mSurfaceControl
        if (surfaceControl == null && Build.VERSION.SDK_INT >= 31) {
            try {
                AttachedSurfaceControl asc = view.getRootSurfaceControl();
                if (asc != null) {
                    Method mGetSc = getHiddenMethod(asc.getClass(), "getSurfaceControl");
                    if (mGetSc != null) {
                        surfaceControl = mGetSc.invoke(asc);
                    }
                    if (surfaceControl == null) {
                        Field fSc = getHiddenField(asc.getClass(), "mSurfaceControl");
                        if (fSc != null) {
                            surfaceControl = fSc.get(asc);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (surfaceControl == null) return;

        // Apply SurfaceControl.Transaction#setSkipScreenshot(SurfaceControl, boolean)
        try {
            Class<?> scClass = Class.forName("android.view.SurfaceControl");
            Class<?> txClass = Class.forName("android.view.SurfaceControl$Transaction");

            try {
                Method mIsValid = getHiddenMethod(scClass, "isValid");
                if (mIsValid != null) {
                    Object valid = mIsValid.invoke(surfaceControl);
                    if (valid instanceof Boolean && !((Boolean) valid)) return;
                }
            } catch (Throwable ignored) {}

            Object tx = txClass.getDeclaredConstructor().newInstance();
            Method mSetSkip = getHiddenMethod(txClass, "setSkipScreenshot", scClass, boolean.class);
            if (mSetSkip != null) {
                mSetSkip.invoke(tx, surfaceControl, skipScreenshot);
                Method mApply = getHiddenMethod(txClass, "apply");
                if (mApply == null) mApply = txClass.getMethod("apply");
                mApply.invoke(tx);
            }
        } catch (Throwable ignored) {}
    }

    private static Method getHiddenMethod(Class<?> clazz, String name, Class<?>... params) {
        Class<?> c = clazz;
        while (c != null) {
            if (metaGetDeclaredMethod != null) {
                try {
                    Method m = (Method) metaGetDeclaredMethod.invoke(c, name, params);
                    if (m != null) {
                        m.setAccessible(true);
                        return m;
                    }
                } catch (Throwable ignored) {}
            }
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static Field getHiddenField(Class<?> clazz, String name) {
        Class<?> c = clazz;
        while (c != null) {
            if (metaGetDeclaredField != null) {
                try {
                    Field f = (Field) metaGetDeclaredField.invoke(c, name);
                    if (f != null) {
                        f.setAccessible(true);
                        return f;
                    }
                } catch (Throwable ignored) {}
            }
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }
}
