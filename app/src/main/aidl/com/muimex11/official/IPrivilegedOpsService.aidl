package com.muimex11.official;

/**
 * Privileged Shizuku UserService for permission-gated operations that fail
 * when executed by a spawned `settings`/`cmd` grandchild process
 * (SecurityException: WRITE_SECURE_SETTINGS / KILL_BACKGROUND_PROCESSES on
 * some ROMs, notably Samsung One UI): settings writes, kill-all and
 * force-stop are executed here, inside the Shizuku server process, through
 * the Settings API / IActivityManager instead of a shell subprocess.
 *
 * Methods return "" on success (writes are read-back verified) or a
 * diagnostic error string including the service UID; null value in
 * putSetting deletes the key.
 */
interface IPrivilegedOpsService {
    int getServiceUid() = 0;
    /** ns is "global", "secure" or "system". */
    String putSetting(String ns, String key, String value) = 1;
    String killAllBackgroundProcesses() = 2;
    String forceStopPackage(String pkg) = 3;
}
