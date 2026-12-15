// 移植自 Operit (AAswordman/Operit, LGPL-3.0) shower shell，经 DSH 实机验证。
// 用途：让 app_process 起的 shell 进程伪造出可用的系统 Context。
package io.github.mangi.eta.agent.virtualdisplay;

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.os.Build;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

@SuppressLint("PrivateApi")
public final class Workarounds {

    private static final Class<?> ACTIVITY_THREAD_CLASS;
    private static final Object ACTIVITY_THREAD;

    static {
        try {
            ACTIVITY_THREAD_CLASS = Class.forName("android.app.ActivityThread");
            Constructor<?> activityThreadConstructor = ACTIVITY_THREAD_CLASS.getDeclaredConstructor();
            activityThreadConstructor.setAccessible(true);
            ACTIVITY_THREAD = activityThreadConstructor.newInstance();

            Field sCurrentActivityThreadField = ACTIVITY_THREAD_CLASS.getDeclaredField("sCurrentActivityThread");
            sCurrentActivityThreadField.setAccessible(true);
            sCurrentActivityThreadField.set(null, ACTIVITY_THREAD);

            Field mSystemThreadField = ACTIVITY_THREAD_CLASS.getDeclaredField("mSystemThread");
            mSystemThreadField.setAccessible(true);
            mSystemThreadField.setBoolean(ACTIVITY_THREAD, true);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private Workarounds() {}

    public static void apply() {
        if (Build.VERSION.SDK_INT >= 31) fillConfigurationController();
        if (!Build.BRAND.equalsIgnoreCase("ONYX")) fillAppInfo();
        fillAppContext();
        fillInstrumentation();
    }

    private static void fillAppInfo() {
        try {
            Class<?> appBindDataClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> appBindDataConstructor = appBindDataClass.getDeclaredConstructor();
            appBindDataConstructor.setAccessible(true);
            Object appBindData = appBindDataConstructor.newInstance();
            ApplicationInfo applicationInfo = new ApplicationInfo();
            applicationInfo.packageName = FakeContext.PACKAGE_NAME;
            Field appInfoField = appBindDataClass.getDeclaredField("appInfo");
            appInfoField.setAccessible(true);
            appInfoField.set(appBindData, applicationInfo);
            Field mBoundApplicationField = ACTIVITY_THREAD_CLASS.getDeclaredField("mBoundApplication");
            mBoundApplicationField.setAccessible(true);
            mBoundApplicationField.set(ACTIVITY_THREAD, appBindData);
        } catch (Throwable ignored) {}
    }

    private static void fillAppContext() {
        try {
            Application app = new Application();
            Field baseField = ContextWrapper.class.getDeclaredField("mBase");
            baseField.setAccessible(true);
            baseField.set(app, FakeContext.get());
            Field mInitialApplicationField = ACTIVITY_THREAD_CLASS.getDeclaredField("mInitialApplication");
            mInitialApplicationField.setAccessible(true);
            mInitialApplicationField.set(ACTIVITY_THREAD, app);
        } catch (Throwable ignored) {}
    }

    private static void fillInstrumentation() {
        try {
            Field instrField = ACTIVITY_THREAD_CLASS.getDeclaredField("mInstrumentation");
            instrField.setAccessible(true);
            if (instrField.get(ACTIVITY_THREAD) == null) {
                instrField.set(ACTIVITY_THREAD, new Instrumentation());
            }
        } catch (Throwable ignored) {}
    }

    private static void fillConfigurationController() {
        try {
            Class<?> configurationControllerClass = Class.forName("android.app.ConfigurationController");
            Class<?> activityThreadInternalClass = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> ctor = configurationControllerClass.getDeclaredConstructor(activityThreadInternalClass);
            ctor.setAccessible(true);
            Object controller = ctor.newInstance(ACTIVITY_THREAD);
            Field field = ACTIVITY_THREAD_CLASS.getDeclaredField("mConfigurationController");
            field.setAccessible(true);
            field.set(ACTIVITY_THREAD, controller);
        } catch (Throwable ignored) {}
    }

    private static Context invokeGetSystemContext(Object activityThread) {
        if (activityThread == null) return null;
        try {
            return (Context) ACTIVITY_THREAD_CLASS.getDeclaredMethod("getSystemContext").invoke(activityThread);
        } catch (Throwable ignored) { return null; }
    }

    private static Context invokeGetSystemUiContext(Object activityThread) {
        if (activityThread == null) return null;
        try {
            return (Context) ACTIVITY_THREAD_CLASS.getDeclaredMethod("getSystemUiContext").invoke(activityThread);
        } catch (Throwable ignored) { return null; }
    }

    private static Object invokeActivityThreadStatic(String methodName) {
        try {
            Method m = ACTIVITY_THREAD_CLASS.getDeclaredMethod(methodName);
            m.setAccessible(true);
            return m.invoke(null);
        } catch (Throwable ignored) { return null; }
    }

    static Context getSystemContext() {
        Context context = invokeGetSystemContext(ACTIVITY_THREAD);
        if (context != null) return context;
        Object current = invokeActivityThreadStatic("currentActivityThread");
        context = invokeGetSystemContext(current);
        if (context != null) return context;
        context = invokeGetSystemUiContext(current);
        if (context != null) return context;
        Object systemMain = invokeActivityThreadStatic("systemMain");
        if (systemMain != null) {
            try {
                Field f = ACTIVITY_THREAD_CLASS.getDeclaredField("sCurrentActivityThread");
                f.setAccessible(true);
                f.set(null, systemMain);
            } catch (Throwable ignored) {}
            context = invokeGetSystemContext(systemMain);
            if (context != null) return context;
            context = invokeGetSystemUiContext(systemMain);
            if (context != null) return context;
        }
        return null;
    }
}
