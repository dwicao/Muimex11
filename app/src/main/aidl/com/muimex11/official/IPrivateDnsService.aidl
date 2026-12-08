package com.muimex11.official;

/**
 * Privileged Shizuku UserService for writing the Private DNS global settings.
 *
 * Runs inside the Shizuku server process (shell UID 2000 or root), so the
 * Settings provider sees the server's own identity instead of a grandchild
 * `settings` process spawned through `sh -c`, whose Binder identity does not
 * reliably carry WRITE_SECURE_SETTINGS (SecurityException, exit 255).
 *
 * Methods return "" on success (verified by read-back) or a diagnostic error
 * string that includes the service UID.
 */
interface IPrivateDnsService {
    int getServiceUid() = 0;
    /** Sets private_dns_mode=hostname and private_dns_specifier={host}. */
    String applyPrivateDns(String host) = 1;
    /** Sets private_dns_mode=default and deletes private_dns_specifier. */
    String clearPrivateDns() = 2;
}
