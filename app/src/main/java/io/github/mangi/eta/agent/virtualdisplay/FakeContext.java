// 移植自 Operit (AAswordman/Operit, LGPL-3.0) shower shell，经 DSH 实机验证。
package io.github.mangi.eta.agent.virtualdisplay;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Process;

import java.lang.reflect.Field;

public final class FakeContext extends ContextWrapper {

    public static final String PACKAGE_NAME = "com.android.shell";

    private static final FakeContext INSTANCE = new FakeContext();

    public static FakeContext get() { return INSTANCE; }

    private FakeContext() { super(Workarounds.getSystemContext()); }

    @Override public String getPackageName() { return PACKAGE_NAME; }
    @Override public String getOpPackageName() { return PACKAGE_NAME; }

    @TargetApi(31)
    @Override
    public AttributionSource getAttributionSource() {
        AttributionSource.Builder builder = new AttributionSource.Builder(Process.SHELL_UID);
        builder.setPackageName(PACKAGE_NAME);
        return builder.build();
    }

    public int getDeviceId() { return 0; }

    @Override public Context getApplicationContext() { return this; }
    @Override public Context createPackageContext(String packageName, int flags) { return this; }

    @SuppressLint("SoonBlockedPrivateApi")
    @Override
    public Object getSystemService(String name) {
        Object service = super.getSystemService(name);
        if (service == null) return null;
        if (Context.CLIPBOARD_SERVICE.equals(name) || "semclipboard".equals(name)) {
            try {
                Field field = service.getClass().getDeclaredField("mContext");
                field.setAccessible(true);
                field.set(service, this);
            } catch (ReflectiveOperationException ignored) {}
        }
        return service;
    }
}
