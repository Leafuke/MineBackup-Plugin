package com.leafuke.minebackup.plugin.command;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ProxiedCommandSender;
import org.bukkit.entity.Player;

public enum CommandAccess {
    STATUS("status", true),
    STATUS_FIX("status.fix", false),
    SAVE("save", true),
    BACKUP("backup", true),
    RESTORE("restore", true),
    RESTORE_CONFIRM("restore.confirm", true),
    RESTORE_CANCEL("restore.cancel", true),
    LIST_CONFIGS("list.configs", true),
    LIST_FOLDERS("list.folders", true),
    LIST_BACKUPS("list.backups", true),
    LIST_CURRENT("list.current", false),
    TARGET_BACKUP("target.backup", true),
    CHECKOUT("checkout", false),
    CLOUD_UPLOAD("cloud.upload", false),
    CLOUD_HISTORY("cloud.sync-history", false),
    CLOUD_STATUS("cloud.status", false),
    AUTO_START("auto.start", true),
    AUTO_REMIND("auto.remind", false),
    AUTO_STOP("auto.stop", true),
    AUTO_STATUS("auto.status", false),
    RELOAD("reload", true);

    private static final String LEGACY = "minebackup.command";
    private final String permission;
    private final boolean legacy;

    CommandAccess(String node, boolean legacy) {
        this.permission = LEGACY + "." + node;
        this.legacy = legacy;
    }

    public boolean allowed(CommandSender sender) {
        return sender.hasPermission(permission)
                || legacy && !sender.isPermissionSet(permission) && sender.hasPermission(LEGACY);
    }

    public static boolean hasAny(CommandSender sender) {
        for (CommandAccess access : values()) {
            if (access.allowed(sender)) return true;
        }
        return false;
    }

    public static boolean isCurrent(CommandSender sender) {
        if (sender instanceof Player player) {
            return player.isOnline() && Bukkit.getPlayer(player.getUniqueId()) == player;
        }
        if (sender instanceof ProxiedCommandSender proxy) {
            return isCurrent(proxy.getCaller()) && isCurrent(proxy.getCallee());
        }
        return true;
    }
}
