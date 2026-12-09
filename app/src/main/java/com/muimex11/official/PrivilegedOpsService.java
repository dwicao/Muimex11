package com.muimex11.official;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.provider.Settings;
import android.system.Os;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Privileged Shizuku UserService running as ADB shell (UID 2000) or root
 * (UID 0). Executes permission-gated operations from the server process
 * itself (see {@link PrivateDnsService} for why the spawned-process
 * identity cannot be relied on for these checks).
 */
public final class PrivilegedOpsService extends IPrivilegedOpsService.Stub {

    private final int ownerUid;
    private final int serviceUid = Os.getuid();
    private final Context context;

    public PrivilegedOpsService(Context context) {
        this.context = context.getApplicationContext();
        ownerUid = context.getApplicationInfo().uid;
    }

    @Override
    public int getServiceUid() {
        requireOwner();
        return serviceUid;
    }

    @Override
    public String putSetting(String ns, String key, String value) {
        requireOwner();
        if (ns == null || key == null || key.isEmpty()) return error("invalid ns/key");
        long identity = Binder.clearCallingIdentity();
        try {
            switch (ns) {
                case "global":
                    Settings.Global.putString(context.getContentResolver(), key, value);
                    break;
                case "secure":
                    Settings.Secure.putString(context.getContentResolver(), key, value);
                    break;
                case "system":
                    Settings.System.putString(context.getContentResolver(), key, value);
                    break;
                default:
                    return error("unknown namespace: " + ns);
            }
            if (value != null) {
                String back = getSettingRaw(ns, key);
                if (back == null || !value.equals(back)) {
                    return error("read-back mismatch: " + ns + "/" + key + "=" + back);
                }
            }
            return "";
        } catch (Exception e) {
            return error(e.toString());
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private String getSettingRaw(String ns, String key) {
        switch (ns) {
            case "global":
                return Settings.Global.getString(context.getContentResolver(), key);
            case "secure":
                return Settings.Secure.getString(context.getContentResolver(), key);
            case "system":
                return Settings.System.getString(context.getContentResolver(), key);
            default:
                return null;
        }
    }

    @Override
    public String killAllBackgroundProcesses() {
        requireOwner();
        long identity = Binder.clearCallingIdentity();
        try {
            Object iam = activityManager();
            Method method = findMethod(iam.getClass(), "killAllBackgroundProcesses");
            method.invoke(iam);
            return "";
        } catch (Exception e) {
            return error("killAllBackgroundProcesses: " + describe(e));
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public String forceStopPackage(String pkg) {
        requireOwner();
        if (pkg == null || pkg.isEmpty()) return error("empty package");
        long identity = Binder.clearCallingIdentity();
        try {
            Object iam = activityManager();
            Method method = findMethod(iam.getClass(), "forceStopPackage");
            int userId = Os.getuid() / 100000;
            method.invoke(iam, pkg, userId);
            return "";
        } catch (Exception e) {
            return error("forceStopPackage(" + pkg + "): " + describe(e));
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private Object activityManager() throws Exception {
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        IBinder binder = (IBinder) serviceManager.getMethod("getService", String.class)
                .invoke(null, "activity");
        if (binder == null) throw new IllegalStateException("activity service not found");
        Class<?> stub = Class.forName("android.app.IActivityManager$Stub");
        return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static Method findMethod(Class<?> clazz, String name) throws NoSuchMethodException {
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name)) return m;
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static String describe(Exception e) {
        Throwable cause = (e instanceof java.lang.reflect.InvocationTargetException
                && e.getCause() != null) ? e.getCause() : e;
        return cause.toString();
    }

    private String error(String detail) {
        return String.format(Locale.US, "uid %d: %s", serviceUid, detail);
    }

    private void requireOwner() {
        if (Binder.getCallingUid() != ownerUid) {
            throw new SecurityException("This service accepts requests from Muimex11 only.");
        }
    }
}
