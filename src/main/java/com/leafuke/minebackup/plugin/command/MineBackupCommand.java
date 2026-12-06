package com.leafuke.minebackup.plugin.command;

import com.leafuke.minebackup.plugin.config.PluginConfig;
import com.leafuke.minebackup.plugin.runtime.PluginRuntime;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static com.leafuke.minebackup.plugin.command.CommandAccess.*;

public final class MineBackupCommand implements TabExecutor {
    record Help(CommandAccess access, String path, String message) {}

    static final List<Help> HELP = List.of(
            new Help(STATUS, "status", "command_help_status"),
            new Help(STATUS_FIX, "status fix", "command_help_status_fix"),
            new Help(STATUS_FIX, "status ask", "command_help_status_ask"),
            new Help(SAVE, "save", "help_save"),
            new Help(BACKUP, "backup", "help_backup"),
            new Help(RESTORE, "restore", "command_help_restore"),
            new Help(RESTORE_CONFIRM, "confirm", "command_help_confirm"),
            new Help(RESTORE_CANCEL, "stop", "command_help_stop"),
            new Help(LIST_CONFIGS, "list configs", "command_help_configs"),
            new Help(LIST_FOLDERS, "list folders", "command_help_folders"),
            new Help(LIST_BACKUPS, "list backups", "command_help_explicit"),
            new Help(LIST_CURRENT, "list backups current", "command_help_current"),
            new Help(TARGET_BACKUP, "target backup", "command_help_target"),
            new Help(CHECKOUT, "checkout", "command_help_checkout"),
            new Help(CLOUD_UPLOAD, "cloud upload", "command_help_upload"),
            new Help(CLOUD_HISTORY, "cloud sync-history", "command_help_history"),
            new Help(CLOUD_STATUS, "cloud status", "command_help_cloud_status"),
            new Help(AUTO_START, "auto start", "command_help_auto_start"),
            new Help(AUTO_REMIND, "auto start remind", "command_help_auto_remind"),
            new Help(AUTO_STOP, "auto stop", "command_help_auto_stop"),
            new Help(AUTO_STATUS, "auto status", "command_help_auto_status"),
            new Help(RELOAD, "reload", "command_help_reload"));

    private final PluginRuntime runtime;
    private final CommandMenus menus;
    private final CatalogCommands catalogs;
    private final CommandTabs tabs;

    public MineBackupCommand(PluginRuntime runtime) {
        this.runtime = runtime;
        this.menus = new CommandMenus(runtime);
        this.catalogs = new CatalogCommands(runtime, menus);
        this.tabs = new CommandTabs(runtime, menus);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!CommandAccess.isCurrent(sender) || !CommandAccess.hasAny(sender)) {
            runtime.messages().send(sender, "no_permission");
            return true;
        }
        try {
            List<String> tokens;
            try {
                tokens = CommandTokenizer.tokenize(args);
            } catch (IllegalArgumentException malformed) {
                throw input("argument_parse_failed");
            }
            switch (tokens.isEmpty() ? "help" : lower(tokens.getFirst())) {
                case "help" -> help(sender, lower(join(tokens, 1, 128)));
                case "status" -> status(sender, tokens);
                case "save" -> simple(sender, tokens, SAVE, "/mb save", () -> runtime.save(sender));
                case "backup" -> invoke(sender, BACKUP, () -> runtime.backupCurrent(sender, join(tokens, 1, 1024)));
                case "restore" -> invoke(sender, RESTORE, () -> catalogs.restore(sender, join(tokens, 1, 2048)));
                case "confirm" -> simple(sender, tokens, RESTORE_CONFIRM, "/mb confirm", () -> runtime.confirmRestore(sender));
                case "stop" -> simple(sender, tokens, RESTORE_CANCEL, "/mb stop", () -> runtime.cancelRestore(sender));
                case "list" -> list(sender, tokens);
                case "target" -> target(sender, tokens);
                case "checkout" -> invoke(sender, CHECKOUT, () -> catalogs.checkout(sender, join(tokens, 1, 2048)));
                case "cloud" -> cloud(sender, tokens);
                case "auto" -> auto(sender, tokens);
                case "reload" -> simple(sender, tokens, RELOAD, "/mb reload", () -> {
                    menus.clear();
                    tabs.clear();
                    runtime.reload(sender);
                });
                case "_action" -> action(sender, tokens);
                default -> runtime.messages().send(sender, "invalid_command");
            }
        } catch (CommandInputException invalid) {
            runtime.messages().send(sender, invalid.key, invalid.arguments);
        }
        return true;
    }

    private void status(CommandSender sender, List<String> tokens) {
        if (tokens.size() == 1) {
            invoke(sender, STATUS, () -> catalogs.status(sender, false));
            return;
        }
        if (tokens.get(1).equalsIgnoreCase("ask")) {
            sized(sender, tokens, STATUS_FIX, 2, "/mb status ask", () -> runtime.fixProject(sender, ""));
            return;
        }
        if (!tokens.get(1).equalsIgnoreCase("fix")) {
            help(sender, "status");
            return;
        }
        invoke(sender, STATUS_FIX, () -> {
            if (tokens.size() == 2) {
                catalogs.status(sender, true);
                return;
            }
            if (tokens.size() > 4) throw input("usage", "/mb status fix <choice> [scope]");
            catalogs.fixProject(sender, required(tokens.get(2), 2048),
                    tokens.size() == 4 ? required(tokens.get(3), 32) : "");
        });
    }

    private void list(CommandSender sender, List<String> tokens) {
        if (tokens.size() < 2) {
            help(sender, "list");
            return;
        }
        switch (lower(tokens.get(1))) {
            case "configs" -> sized(sender, tokens, LIST_CONFIGS, 2, "/mb list configs",
                    () -> catalogs.configs(sender));
            case "folders" -> sized(sender, tokens, LIST_FOLDERS, 3, "/mb list folders <config-ref>",
                    () -> catalogs.folders(sender, required(tokens.get(2), 2048)));
            case "backups" -> {
                if (tokens.size() == 2 && !LIST_CURRENT.allowed(sender) && LIST_BACKUPS.allowed(sender)) {
                    help(sender, "list backups");
                    return;
                }
                if (tokens.size() == 2 || tokens.get(2).equalsIgnoreCase("current")) {
                    invoke(sender, LIST_CURRENT, () -> {
                        if (tokens.size() > 4) throw input("usage", "/mb list backups [current [page]]");
                        int page = tokens.size() == 4 ? positiveInt(tokens.get(3), "command_invalid_page") : 1;
                        catalogs.currentBackups(sender, page);
                    });
                } else {
                    sized(sender, tokens, LIST_BACKUPS, 4, "/mb list backups <config-ref> <target-ref>",
                            () -> catalogs.explicitBackups(sender, required(tokens.get(2), 2048),
                                    required(tokens.get(3), 2048)));
                }
            }
            default -> help(sender, "list");
        }
    }

    private void target(CommandSender sender, List<String> tokens) {
        invoke(sender, TARGET_BACKUP, () -> {
            if (tokens.size() < 4 || !tokens.get(1).equalsIgnoreCase("backup"))
                throw input("usage", "/mb target backup <config-ref> <target-ref> [comment]");
            runtime.targetBackup(sender, required(tokens.get(2), 2048), required(tokens.get(3), 2048),
                    join(tokens, 4, 1024));
        });
    }

    private void cloud(CommandSender sender, List<String> tokens) {
        if (tokens.size() < 2) {
            help(sender, "cloud");
            return;
        }
        switch (lower(tokens.get(1))) {
            case "upload" -> invoke(sender, CLOUD_UPLOAD, () -> catalogs.upload(sender, join(tokens, 2, 2048)));
            case "sync-history" -> sized(sender, tokens, CLOUD_HISTORY, 2, "/mb cloud sync-history",
                    () -> catalogs.cloudHistory(sender));
            case "status" -> invoke(sender, CLOUD_STATUS, () -> {
                if (tokens.size() == 2) runtime.messages().send(sender, "cloud_status_usage");
                else if (tokens.size() == 4) catalogs.cloudStatus(sender, uuid(tokens.get(2)), uuid(tokens.get(3)));
                else throw input("usage", "/mb cloud status <domain-uuid> <operation-uuid>");
            });
            default -> help(sender, "cloud");
        }
    }

    private void auto(CommandSender sender, List<String> tokens) {
        if (tokens.size() < 2) {
            help(sender, "auto");
            return;
        }
        switch (lower(tokens.get(1))) {
            case "stop" -> sized(sender, tokens, AUTO_STOP, 2, "/mb auto stop", () -> runtime.stopAutoBackup(sender));
            case "status" -> sized(sender, tokens, AUTO_STATUS, 2, "/mb auto status", () -> runtime.autoStatus(sender));
            case "start" -> {
                if (tokens.size() < 3 || tokens.size() > 4) {
                    help(sender, "auto start");
                    return;
                }
                String mode = tokens.size() == 4 ? lower(tokens.get(3)) : "backup";
                boolean remind = mode.equals("remind");
                if (!remind && !mode.equals("backup")) {
                    help(sender, "auto start");
                    return;
                }
                invoke(sender, remind ? AUTO_REMIND : AUTO_START, () -> {
                    int minutes;
                    try {
                        minutes = Integer.parseInt(tokens.get(2));
                    } catch (NumberFormatException malformed) {
                        throw input("invalid_minutes_number");
                    }
                    int maximum = PluginConfig.MAX_AUTO_BACKUP_INTERVAL_MINUTES;
                    if (minutes < 1 || minutes > maximum) throw input("invalid_minutes_range", maximum);
                    runtime.startAutoBackup(sender, minutes, remind);
                });
            }
            default -> help(sender, "auto");
        }
    }

    private void action(CommandSender sender, List<String> tokens) {
        if (tokens.size() != 3) throw input("command_menu_expired");
        UUID token;
        try {
            token = UUID.fromString(tokens.get(1));
        } catch (IllegalArgumentException malformed) {
            throw input("command_menu_expired");
        }
        menus.click(sender, token, positiveInt(tokens.get(2), "command_menu_expired"));
    }

    private void help(CommandSender sender, String topic) {
        var visible = HELP.stream().filter(item -> item.access.allowed(sender)
                && (topic.isEmpty() || item.path.equals(topic) || item.path.startsWith(topic + " "))).toList();
        if (visible.isEmpty()) {
            runtime.messages().send(sender, "invalid_command");
            return;
        }
        runtime.messages().send(sender, "help_title");
        visible.forEach(item -> runtime.messages().send(sender, item.message));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!Bukkit.isPrimaryThread() || !CommandAccess.isCurrent(sender) || !CommandAccess.hasAny(sender)) return List.of();
        return tabs.complete(sender, args);
    }

    private void simple(CommandSender sender, List<String> tokens, CommandAccess access, String usage, Runnable action) {
        sized(sender, tokens, access, 1, usage, action);
    }

    private void sized(CommandSender sender, List<String> tokens, CommandAccess access, int count, String usage, Runnable action) {
        invoke(sender, access, () -> {
            if (tokens.size() != count) throw input("usage", usage);
            action.run();
        });
    }

    private void invoke(CommandSender sender, CommandAccess access, Runnable action) {
        if (access.allowed(sender)) action.run();
        else runtime.messages().send(sender, "no_permission");
    }

    private static int positiveInt(String raw, String message) {
        try {
            int value = Integer.parseInt(raw);
            if (value > 0) return value;
        } catch (NumberFormatException ignored) {
        }
        throw input(message);
    }

    private static UUID uuid(String raw) {
        try {
            UUID id = UUID.fromString(raw);
            if (id.toString().equalsIgnoreCase(raw)) return id;
        } catch (IllegalArgumentException ignored) {
        }
        throw input("command_invalid_uuid");
    }

    private static String required(String value, int maximum) {
        if (value.isBlank() || value.length() > maximum || value.codePoints().anyMatch(Character::isISOControl))
            throw input("invalid_text", maximum);
        return value;
    }

    private static String join(List<String> tokens, int start, int maximum) {
        if (start >= tokens.size()) return "";
        return required(String.join(" ", tokens.subList(start, tokens.size())).strip(), maximum);
    }

    static String lower(String value) { return value.toLowerCase(Locale.ROOT); }

    private static CommandInputException input(String key, Object... arguments) {
        return new CommandInputException(key, arguments);
    }

    private static final class CommandInputException extends IllegalArgumentException {
        private final String key;
        private final Object[] arguments;

        private CommandInputException(String key, Object... arguments) {
            this.key = key;
            this.arguments = arguments;
        }
    }
}
