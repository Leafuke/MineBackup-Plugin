package com.leafuke.minebackup.plugin.command;

import com.leafuke.minebackup.plugin.command.CommandMenus.Origin;
import com.leafuke.minebackup.plugin.runtime.PluginRuntime;
import org.bukkit.command.CommandSender;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.leafuke.minebackup.plugin.command.CommandAccess.*;
import static com.leafuke.minebackup.plugin.command.MineBackupCommand.lower;

/** Bukkit tab completion reads a short-lived, binding-specific cache without waiting for I/O. */
final class CommandTabs {
    private static final long FRESH_TIME = Duration.ofSeconds(8).toNanos();
    private static final long READ_TIME = Duration.ofSeconds(130).toNanos();
    private static final int MAX_CACHED_QUERIES = 32;
    private final PluginRuntime runtime;
    private final CommandMenus menus;
    private final LinkedHashMap<Query, Entry> cache = new LinkedHashMap<>();

    private record Query(Origin origin, String view, String filter) {}
    private record Choice(String argument, String display) {}

    private static final class Entry {
        List<Choice> choices = List.of();
        long deadline = System.nanoTime() + READ_TIME;
    }

    CommandTabs(PluginRuntime runtime, CommandMenus menus) {
        this.runtime = runtime;
        this.menus = menus;
    }

    void clear() { cache.clear(); }

    List<String> complete(CommandSender sender, String[] args) {
        String last = args.length == 0 ? "" : args[args.length - 1];
        var help = MineBackupCommand.HELP.stream().filter(item -> item.access().allowed(sender)).toList();
        if (args.length <= 1) {
            return staticChoices(Stream.concat(Stream.of("help"), help.stream().map(item -> item.path().split(" ", 2)[0]))
                    .distinct(), last);
        }
        String root = lower(args[0]);
        if (args.length == 2) {
            Stream<String> children = help.stream().map(item -> item.path().split(" ", 3))
                    .filter(parts -> parts.length > 1 && parts[0].equals(root)).map(parts -> parts[1]).distinct();
            if (root.equals("help")) return staticChoices(help.stream().map(MineBackupCommand.Help::path).distinct(), last);
            if (root.equals("checkout") && CHECKOUT.allowed(sender)) return branches(sender, last);
            if (root.equals("restore") && RESTORE.allowed(sender)) return backups(sender, RESTORE, last);
            return staticChoices(children, last);
        }
        String sub = lower(args[1]);
        return switch (root) {
            case "status" -> sub.equals("fix") && STATUS_FIX.allowed(sender) ? projects(args, last) : List.of();
            case "list" -> list(sender, args, sub, last);
            case "target" -> sub.equals("backup") && TARGET_BACKUP.allowed(sender)
                    ? explicit(sender, TARGET_BACKUP, args, last) : List.of();
            case "cloud" -> sub.equals("upload") && args.length == 3 && CLOUD_UPLOAD.allowed(sender)
                    ? backups(sender, CLOUD_UPLOAD, last) : List.of();
            case "auto" -> sub.equals("start") && args.length == 4 ? automationModes(sender, last) : List.of();
            default -> List.of();
        };
    }

    private List<String> projects(String[] args, String last) {
        Origin origin = menus.origin();
        var choices = origin.client().status().choices().stream()
                .filter(choice -> !choice.target().isBlank()).toList();
        if (args.length == 3) {
            return matches(choices.stream().map(choice -> new Choice(choice.key(), choice.display())).toList(), last);
        }
        if (args.length == 4) {
            String key = unquote(args[2]);
            return staticChoices(choices.stream().filter(choice -> choice.key().equals(key))
                    .map(choice -> choice.scope()).distinct(), last);
        }
        return List.of();
    }

    private List<String> list(CommandSender sender, String[] args, String sub, String last) {
        if (sub.equals("folders") && args.length == 3 && LIST_FOLDERS.allowed(sender))
            return configs(sender, LIST_FOLDERS, last);
        if (!sub.equals("backups")) return List.of();
        if (args.length == 3) {
            List<String> result = new ArrayList<>();
            if (LIST_CURRENT.allowed(sender) && "current".startsWith(lower(last))) result.add("current");
            if (LIST_BACKUPS.allowed(sender)) result.addAll(configs(sender, LIST_BACKUPS, last));
            return result.stream().distinct().toList();
        }
        if (args[2].equalsIgnoreCase("current"))
            return args.length == 4 && LIST_CURRENT.allowed(sender) ? staticChoices(Stream.of("1"), last) : List.of();
        return LIST_BACKUPS.allowed(sender) ? explicit(sender, LIST_BACKUPS, args, last) : List.of();
    }

    private List<String> explicit(CommandSender sender, CommandAccess access, String[] args, String last) {
        if (args.length == 3) return configs(sender, access, last);
        if (args.length != 4) return List.of();
        Origin origin = menus.origin();
        String config = unquote(args[2]);
        if (config.isBlank() || config.length() > 2048 || config.codePoints().anyMatch(Character::isISOControl)
                || origin.binding() == null) return List.of();
        return lookup(sender, access, new Query(origin, "targets", config), last,
                () -> CommandCatalog.targets(origin, config).thenApply(items ->
                        items.stream().map(item -> new Choice(item.ref(), item.label())).toList()));
    }

    private List<String> configs(CommandSender sender, CommandAccess access, String last) {
        Origin origin = menus.origin();
        if (origin.binding() == null) return List.of();
        return lookup(sender, access, new Query(origin, "configs", ""), last,
                () -> CommandCatalog.configs(origin).thenApply(items ->
                        items.stream().map(item -> new Choice(item.ref(), item.label())).toList()));
    }

    private List<String> backups(CommandSender sender, CommandAccess access, String last) {
        Origin origin = menus.origin();
        if (!CommandCatalog.worldOffers(origin, access == CLOUD_UPLOAD ? "cloudUpload" : "restoreSidecar")) return List.of();
        return lookup(sender, access, new Query(origin, "backups", ""), last,
                () -> CommandCatalog.current(origin, null).thenApply(items -> items.entries().stream()
                        .filter(CommandCatalog.Backup::usable).map(item -> new Choice(item.ref(),
                                item.label() + " " + item.comment() + " " + (item.createdAt() == null ? "" : item.createdAt()))).toList()));
    }

    private List<String> branches(CommandSender sender, String last) {
        Origin origin = menus.origin();
        if (!CommandCatalog.branchesAvailable(origin, true)) return List.of();
        return lookup(sender, CHECKOUT, new Query(origin, "branches", ""), last,
                () -> CommandCatalog.branches(origin, false).thenApply(catalog -> catalog.entries().stream()
                        .map(item -> new Choice(item.id().toString(), item.name())).toList()));
    }

    private static List<String> automationModes(CommandSender sender, String last) {
        var modes = Stream.<String>builder();
        if (AUTO_START.allowed(sender)) modes.add("backup");
        if (AUTO_REMIND.allowed(sender)) modes.add("remind");
        return staticChoices(modes.build(), last);
    }

    private List<String> lookup(CommandSender sender, CommandAccess access, Query query, String last,
                                Supplier<CompletableFuture<List<Choice>>> queryData) {
        long now = System.nanoTime();
        cache.entrySet().removeIf(cached -> now - cached.getValue().deadline >= 0
                || !cached.getKey().origin.current(runtime));
        if (!query.origin.current(runtime)) return List.of();
        Entry cached = cache.get(query);
        if (cached != null) return matches(cached.choices, last);
        if (cache.size() >= MAX_CACHED_QUERIES) cache.pollFirstEntry();
        Entry entry = new Entry();
        cache.put(query, entry);
        queryData.get().whenComplete((choices, failure) -> runtime.onMain(() -> {
            if (cache.get(query) != entry) return;
            if (!query.origin.current(runtime) || !CommandAccess.isCurrent(sender) || !access.allowed(sender)) {
                cache.remove(query);
                return;
            }
            entry.choices = failure == null ? choices : List.of();
            entry.deadline = System.nanoTime() + FRESH_TIME;
        }));
        return List.of();
    }

    private static List<String> staticChoices(Stream<String> values, String last) {
        String prefix = lower(last);
        return values.filter(value -> lower(value).startsWith(prefix)).toList();
    }

    private static List<String> matches(List<Choice> values, String last) {
        String prefix = lower(unquote(last));
        return values.stream().filter(value -> lower(value.argument).contains(prefix) || lower(value.display).contains(prefix))
                .map(Choice::argument).filter(CommandTabs::validArgument).distinct().limit(48).map(CommandTabs::quote).toList();
    }

    private static boolean validArgument(String value) {
        return !value.isBlank() && value.length() <= 2048 && value.codePoints().noneMatch(Character::isISOControl);
    }

    private static String unquote(String value) {
        if (value.startsWith("\"")) value = value.substring(1);
        if (value.endsWith("\"")) value = value.substring(0, value.length() - 1);
        return value.replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static String quote(String value) {
        if (value.indexOf('"') < 0 && value.indexOf('\\') < 0 && value.codePoints().noneMatch(Character::isWhitespace))
            return value;
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
