package com.muimex11.official;

import android.content.Context;
import android.os.Binder;
import android.provider.Settings;
import android.system.Os;

import java.util.Locale;

/**
 * Privileged Shizuku UserService running as ADB shell (UID 2000) or root (UID 0).
 *
 * Writes Private DNS through the Settings API from the Shizuku server process
 * itself. {@code SettingsProvider.mutateGlobalSetting} enforces
 * {@code WRITE_SECURE_SETTINGS} via {@code checkCallingOrSelfPermission} on the
 * calling process; a grandchild {@code settings} binary spawned by
 * {@code Shizuku.newProcess -> sh -c} does not reliably carry that identity
 * (reported as SecurityException / exit 255 on stock-based ROMs), while this
 * process is the identity Shizuku was granted at start. Clearing the calling
 * identity makes the provider evaluate this process, not the app.
 */
public final class PrivateDnsService extends IPrivateDnsService.Stub {
    static final int ROOT_UID = 0;
    static final int SHELL_UID = 2000;

    // Settings.Global.PRIVATE_DNS_* are @hide; use the wire names directly.
    private static final String KEY_MODE = "private_dns_mode";
    private static final String KEY_SPECIFIER = "private_dns_specifier";
    private static final String MODE_HOSTNAME = "hostname";
    private static final String MODE_DEFAULT = "default";

    private final int ownerUid;
    private final int serviceUid = Os.getuid();
    private final Context context;

    public PrivateDnsService(Context context) {
        this.context = context.getApplicationContext();
        ownerUid = context.getApplicationInfo().uid;
    }

    @Override
    public int getServiceUid() {
        requireOwner();
        return serviceUid;
    }

    @Override
    public String applyPrivateDns(String host) {
        requireOwner();
        if (!isValidHost(host)) return error("invalid DNS hostname: " + host);
        long identity = Binder.clearCallingIdentity();
        try {
            // Specifier first, so "hostname" mode never points at a stale host.
            Settings.Global.putString(context.getContentResolver(), KEY_SPECIFIER, host);
            Settings.Global.putString(context.getContentResolver(), KEY_MODE, MODE_HOSTNAME);
            String mode = Settings.Global.getString(context.getContentResolver(), KEY_MODE);
            String spec = Settings.Global.getString(context.getContentResolver(), KEY_SPECIFIER);
            if (!MODE_HOSTNAME.equals(mode) || spec == null || !host.equalsIgnoreCase(spec.trim())) {
                return error("read-back mismatch: mode=" + mode + " specifier=" + spec);
            }
            return "";
        } catch (Exception e) {
            return error(e.toString());
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public String clearPrivateDns() {
        requireOwner();
        long identity = Binder.clearCallingIdentity();
        try {
            Settings.Global.putString(context.getContentResolver(), KEY_MODE, MODE_DEFAULT);
            Settings.Global.putString(context.getContentResolver(), KEY_SPECIFIER, null);
            String mode = Settings.Global.getString(context.getContentResolver(), KEY_MODE);
            if (MODE_HOSTNAME.equals(mode)) {
                return error("read-back mismatch: mode still hostname after clear");
            }
            return "";
        } catch (Exception e) {
            return error(e.toString());
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private String error(String detail) {
        return String.format(Locale.US, "uid %d: %s", serviceUid, detail);
    }

    private void requireOwner() {
        if (Binder.getCallingUid() != ownerUid) {
            throw new SecurityException("This service accepts requests from Muimex11 only.");
        }
    }

    static boolean isValidHost(String host) {
        if (host == null || host.length() < 1 || host.length() > 253) return false;
        if (host.indexOf(' ') >= 0 || host.indexOf('\'') >= 0 || host.indexOf('"') >= 0
                || host.indexOf(';') >= 0 || host.indexOf('&') >= 0
                || host.indexOf('|') >= 0 || host.indexOf('$') >= 0
                || host.indexOf('`') >= 0 || host.indexOf('\\') >= 0) {
            return false;
        }
        if (host.length() == 1) return Character.isLetterOrDigit(host.charAt(0));
        return host.matches("^[A-Za-z0-9][A-Za-z0-9.-]*[A-Za-z0-9]$");
    }
}
