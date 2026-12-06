package com.leafuke.minebackup.plugin.command;

import com.leafuke.minebackup.plugin.command.CommandCatalog.Backup;
import com.leafuke.minebackup.plugin.command.CommandCatalog.Backups;
import com.leafuke.minebackup.plugin.command.CommandCatalog.Branch;
import com.leafuke.minebackup.plugin.command.CommandCatalog.Branches;
import com.leafuke.minebackup.plugin.command.CommandCatalog.Named;
import com.leafuke.minebackup.plugin.command.CommandMenus.Menu;
import com.leafuke.minebackup.plugin.command.CommandMenus.Origin;
import com.leafuke.minebackup.plugin.command.CommandMenus.Page;
import com.leafuke.minebackup.plugin.interop.InteropClient.Choice;
import com.leafuke.minebackup.plugin.interop.InteropWire;
import com.leafuke.minebackup.plugin.runtime.PluginRuntime;
import org.bukkit.command.CommandSender;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import static com.leafuke.minebackup.plugin.command.CommandAccess.*;
import static com.leafuke.minebackup.plugin.interop.InteropWire.object;

/** Runs private catalog reads and confirms exact references before calling the runtime. */
final class CatalogCommands {
    private static final int PAGE_SIZE = 5;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT);
    private final PluginRuntime runtime;
    private final CommandMenus menus;

    CatalogCommands(PluginRuntime runtime, CommandMenus menus) {
        this.runtime = runtime;
        this.menus = menus;
    }

    private record Selection(Backups view, Backup backup, Backups originalActive) {}

    private record Slice(int page, int pages, int from, int to) {
        static Slice forSize(int requested, int size) {
            int pages = Math.max(1, Math.ceilDiv(size, PAGE_SIZE));
            int page = Math.clamp(requested, 1, pages);
            int from = (page - 1) * PAGE_SIZE;
            return new Slice(page, pages, from, Math.min(size, from + PAGE_SIZE));
        }
    }

    void status(CommandSender sender, boolean projectsOnly) {
        var client = runtime.link();
        var world = client.world();
        var access = projectsOnly ? STATUS_FIX : STATUS;
        client.refresh().whenComplete((status, error) -> runtime.onMain(() -> {
            if (client.world() != world || !CommandAccess.isCurrent(sender) || !access.allowed(sender)) return;
            if (error != null) {
                runtime.messages().send(sender, "link.unverified");
                return;
            }
            if (!projectsOnly) runtime.status(sender).forEach(sender::sendMessage);
            if (STATUS_FIX.allowed(sender)) projectChoices(sender, 1);
        }));
    }

    private void projectChoices(CommandSender sender, int requested) {
        Origin origin = menus.origin();
        Menu menu = menus.open(sender, origin, STATUS_FIX);
        var preference = origin.client().preference();
        var choices = origin.client().status().choices().stream().filter(choice -> !choice.target().isBlank()).toList();
        Page page = menus.new Page(menu);
        page.text(preference.fixed() ? "command_project_fixed" : "command_project_unset",
                clean(preference.pinnedLabel(), 140)).send();
        if (origin.bound()) page.text("command_project_current", clean(origin.binding().choice().display(), 160)).send();
        if (choices.isEmpty()) {
            page.text("command_project_no_choices").send();
            return;
        }
        page.text("command_project_choices").send();
        Slice slice = Slice.forSize(requested, choices.size());
        for (Choice choice : choices.subList(slice.from, slice.to)) {
            page.text("command_project_choice", clean(choice.display(), 140), scopeName(sender, choice.scope()))
                    .literal("  [" + clean(choice.key(), 140) + "] ", clean(choice.key(), 1024))
                    .action("command_project_fix", STATUS_FIX, () -> fixProject(menu.sender, menu.origin, choice.key(), choice.scope()))
                    .send();
        }
        navigation(page, slice, STATUS_FIX, number -> projectChoices(sender, number));
    }

    void fixProject(CommandSender sender, String key, String scope) {
        fixProject(sender, menus.origin(), key, scope);
    }

    private void fixProject(CommandSender sender, Origin origin, String key, String scope) {
        if (!origin.current(runtime) || origin.world() == null) {
            runtime.messages().send(sender, "command_menu_expired");
            return;
        }
        var matches = origin.client().status().choices().stream()
                .filter(choice -> !choice.target().isBlank() && choice.key().equals(key)
                        && (scope.isEmpty() || choice.scope().equals(scope))).toList();
        if (matches.size() != 1) {
            runtime.messages().send(sender, "command_project_select_exact");
            return;
        }
        Choice choice = matches.getFirst();
        runtime.fixProject(sender, choice.key(), choice.scope());
    }

    void configs(CommandSender sender) {
        Menu menu = open(sender, LIST_CONFIGS, false);
        if (menu != null) read(menu, CommandCatalog.configs(menu.origin),
                items -> showNamed(menu, items, 1, "list_configs_title", ""));
    }

    void folders(CommandSender sender, String config) {
        Menu menu = open(sender, LIST_FOLDERS, false);
        if (menu != null) read(menu, CommandCatalog.targets(menu.origin, config),
                items -> showNamed(menu, items, 1, "list_folders_title", config));
    }

    private void showNamed(Menu menu, List<Named> items, int requested, String title, String argument) {
        Page page = menus.new Page(menu);
        page.text(title, clean(argument, 180)).send();
        if (items.isEmpty()) page.text("list_empty").send();
        Slice slice = Slice.forSize(requested, items.size());
        for (Named item : items.subList(slice.from, slice.to)) {
            page.literal("  " + clean(item.label(), 110), clean(item.ref(), 1024))
                    .literal("  [" + clean(item.ref(), 180) + "]", "").send();
        }
        navigation(page, slice, menu.access,
                next -> showNamed(menus.open(menu.sender, menu.origin, menu.access), items, next, title, argument));
    }

    void explicitBackups(CommandSender sender, String config, String target) {
        Menu menu = open(sender, LIST_BACKUPS, false);
        if (menu == null) return;
        resolveTarget(menu, config, target, selected -> read(menu, CommandCatalog.flat(menu.origin, selected.ref()),
                backups -> showExplicitBackups(menu, config, selected, backups, 1)));
    }

    private void showExplicitBackups(Menu menu, String config, Named target, Backups backups, int requested) {
        Page page = menus.new Page(menu);
        page.text("list_backups_title", clean(config, 120), clean(target.label(), 120)).send();
        page.text("command_explicit_read_only").send();
        if (backups.entries().isEmpty()) page.text("list_empty").send();
        Slice slice = Slice.forSize(requested, backups.entries().size());
        for (Backup entry : backups.entries().subList(slice.from, slice.to)) {
            backupLabel(page, entry);
            page.literal("  [" + clean(entry.ref(), 180) + "]", "").send();
        }
        navigation(page, slice, LIST_BACKUPS, next ->
                showExplicitBackups(menus.open(menu.sender, menu.origin, menu.access), config, target, backups, next));
    }

    private void resolveTarget(Menu menu, String config, String target, Consumer<Named> action) {
        read(menu, CommandCatalog.targets(menu.origin, config), items -> {
            List<Named> exact = items.stream().filter(item -> item.ref().equals(target)).toList();
            List<Named> matches = exact.isEmpty() ? items.stream().filter(item -> item.label().equals(target)).toList() : exact;
            if (matches.size() == 1) action.accept(matches.getFirst());
            else runtime.messages().send(menu.sender, "command_target_select_exact");
        });
    }

    void currentBackups(CommandSender sender, int page) {
        Menu menu = open(sender, LIST_CURRENT, true);
        if (menu != null) read(menu, CommandCatalog.current(menu.origin, null), data -> showBackups(menu, data, page));
    }

    private void showBackups(Menu menu, Backups backups, int requested) {
        boolean upload = menu.access == CLOUD_UPLOAD;
        Page page = menus.new Page(menu);
        page.text(upload ? "command_cloud_pick" : "command_backups_current", backups.entries().size()).send();
        if (backups.filtered()) {
            page.text("command_backups_branch", branchName(menu.sender, backups.activeName()),
                    branchName(menu.sender, backups.viewedName())).send();
            if (backups.divergent()) page.text("command_backups_divergent").send();
            if (CommandCatalog.branchesAvailable(menu.origin, false))
                page.action("command_view_branches", menu.access, () -> browseBranches(menu)).literal(" ", "");
            if (!Objects.equals(backups.active(), backups.viewed())) {
                page.action("command_back_to_active", menu.access, () -> {
                    Menu next = menus.open(menu.sender, menu.origin, menu.access);
                    read(next, CommandCatalog.current(next.origin, null), data -> showBackups(next, data, 1));
                }).literal(" ", "");
                if (!upload && CommandCatalog.branchesAvailable(menu.origin, true)) {
                    page.action("command_checkout_this", CHECKOUT, () -> lookupCheckout(menu.sender, menu.origin, backups.viewed()));
                }
            }
            page.send();
        } else {
            page.text(menu.origin.binding().endpoint().product().equals("folderrewind")
                    ? "command_catalog_all" : "command_catalog_flat").send();
        }
        if (backups.entries().isEmpty()) page.text("list_empty").send();
        Slice slice = Slice.forSize(requested, backups.entries().size());
        for (Backup entry : backups.entries().subList(slice.from, slice.to)) {
            backupLabel(page, entry);
            if (entry.usable()) {
                var selection = new Selection(backups, entry, null);
                if (!upload && CommandCatalog.worldOffers(menu.origin, "restoreSidecar")) page.literal(" ", "").action("command_restore_action", RESTORE,
                        () -> prepareRestore(menu.sender, menu.origin, menu.access, selection));
                if (CommandCatalog.worldOffers(menu.origin, "cloudUpload")) page.literal(" ", "")
                        .action("command_cloud_upload_action", CLOUD_UPLOAD,
                                () -> revalidate(menu.sender, menu.origin, menu.access, CLOUD_UPLOAD, selection,
                                        () -> runtime.cloudUpload(menu.sender, menu.origin.binding(), entry.ref())));
            } else {
                page.literal(" ", "").text(entry.local() ? "command_backup_not_ready" : "command_backup_remote");
            }
            page.send();
        }
        navigation(page, slice, menu.access, number ->
                showBackups(menus.open(menu.sender, menu.origin, menu.access), backups, number));
    }

    private void browseBranches(Menu previous) {
        Menu menu = menus.open(previous.sender, previous.origin, previous.access);
        read(menu, CommandCatalog.branches(menu.origin, true), branches -> showBranches(menu, branches, 1, false));
    }

    private void showBranches(Menu menu, Branches branches, int requested, boolean checkout) {
        Page page = menus.new Page(menu);
        page.text(checkout ? "command_checkout_pick" : "command_branches_title",
                branchName(menu.sender, branches.activeName())).send();
        page.text("command_branch_source", clean(branches.project(), 140), clean(branches.source(), 140)).send();
        if (branches.entries().isEmpty()) page.text("list_empty").send();
        Slice slice = Slice.forSize(requested, branches.entries().size());
        for (Branch entry : branches.entries().subList(slice.from, slice.to)) {
            String label = clean(entry.name(), 110) + " [" + entry.id() + "]";
            if (checkout) {
                if (entry.update() != null) page.actionLabel(label, CHECKOUT, () -> preview(menu.sender, menu.origin, entry));
                else page.literal(label, "");
                page.literal(" ", "").legacy(branchState(menu.sender, entry.state()));
            } else {
                page.actionLabel(label, menu.access, () -> {
                    Menu selected = menus.open(menu.sender, menu.origin, menu.access);
                    read(selected, CommandCatalog.current(menu.origin, entry.id()), data -> showBackups(selected, data, 1));
                });
            }
            page.send();
        }
        navigation(page, slice, menu.access, next ->
                showBranches(menus.open(menu.sender, menu.origin, menu.access), branches, next, checkout));
    }

    void restore(CommandSender sender, String reference) {
        Menu menu = open(sender, RESTORE, true);
        if (menu == null || !ensureWorldCapability(menu, "restoreSidecar")) return;
        if (reference.isEmpty()) {
            read(menu, CommandCatalog.latest(menu.origin), backup -> {
                if (backup == null) runtime.messages().send(sender, "command_backup_select_exact");
                else findBackup(menu, backup.ref(), candidate -> prepareRestore(sender, menu.origin, RESTORE, candidate));
            });
        } else {
            findBackup(menu, reference, candidate -> prepareRestore(sender, menu.origin, RESTORE, candidate));
        }
    }

    void upload(CommandSender sender, String reference) {
        Menu menu = open(sender, CLOUD_UPLOAD, true);
        if (menu == null || !ensureWorldCapability(menu, "cloudUpload")) return;
        if (reference.isEmpty()) read(menu, CommandCatalog.current(menu.origin, null), data -> showBackups(menu, data, 1));
        else findBackup(menu, reference, current -> runtime.cloudUpload(sender, menu.origin.binding(), current.backup.ref()));
    }

    void cloudHistory(CommandSender sender) {
        Menu menu = open(sender, CLOUD_HISTORY, true);
        if (menu != null && ensureWorldCapability(menu, "cloudHistoryPull")) runtime.cloudHistory(sender, menu.origin.binding());
    }

    void cloudStatus(CommandSender sender, UUID domain, UUID operation) {
        Origin origin = menus.origin();
        if (!origin.bound()) {
            runtime.sendRouteProblem(sender);
            return;
        }
        if (!origin.binding().endpoint().domain().equals(domain)) {
            runtime.messages().send(sender, "minebackup.cloud.unknown");
            return;
        }
        runtime.observe(sender, domain, operation);
    }

    private void findBackup(Menu menu, String argument, Consumer<Selection> use) {
        read(menu, CommandCatalog.current(menu.origin, null), active -> {
            var exact = active.entries().stream().filter(backup -> backup.ref().equals(argument)).toList();
            if (!exact.isEmpty() || !active.filtered()) {
                selectBackup(menu, exact.isEmpty() ? backupsMatching(active, argument) : exact, active, null, use);
                return;
            }
            read(menu, CommandCatalog.flat(menu.origin, menu.origin.binding().choice().target()), all -> {
                var matches = backupsMatching(all, argument);
                if (matches.size() == 1) {
                    var inActive = active.entries().stream()
                            .filter(backup -> backup.ref().equals(matches.getFirst().ref())).toList();
                    if (!inActive.isEmpty()) {
                        selectBackup(menu, inActive, active, null, use);
                        return;
                    }
                }
                selectBackup(menu, matches, all, active, use);
            });
        });
    }

    private static List<Backup> backupsMatching(Backups view, String argument) {
        var exact = view.entries().stream().filter(backup -> backup.ref().equals(argument)).toList();
        return exact.isEmpty() ? view.entries().stream().filter(backup -> backup.label().equals(argument)).toList() : exact;
    }

    private void selectBackup(Menu menu, List<Backup> matches, Backups view, Backups active, Consumer<Selection> use) {
        if (matches.size() != 1) {
            runtime.messages().send(menu.sender, "command_backup_select_exact");
            return;
        }
        Backup selected = matches.getFirst();
        if (!selected.usable()) {
            runtime.messages().send(menu.sender, selected.local() ? "command_backup_not_ready" : "command_backup_remote");
            return;
        }
        use.accept(new Selection(view, selected, active));
    }

    private void prepareRestore(CommandSender sender, Origin origin, CommandAccess access, Selection selection) {
        Backups view = selection.view;
        boolean cross = selection.originalActive != null || !Objects.equals(view.active(), view.viewed());
        if (!cross) {
            Runnable submit = () -> {
                List<Path> roots = runtime.coveragePaths(origin.binding());
                if (roots.isEmpty()) runtime.messages().send(sender, "command_menu_expired");
                else runtime.restoreSelected(sender, origin.binding(), selection.backup.ref(), List.copyOf(roots));
            };
            if (access == RESTORE) submit.run();
            else revalidate(sender, origin, access, RESTORE, selection, submit);
            return;
        }
        Menu menu = menus.open(sender, origin, access);
        Page page = menus.new Page(menu);
        String active = branchName(sender, selection.originalActive == null ? view.activeName() : selection.originalActive.activeName());
        if (selection.originalActive == null) {
            page.text("command_restore_other_branch", clean(selection.backup.label(), 140), branchName(sender, view.viewedName()), active).send();
        } else {
            page.text("command_restore_other_history", clean(selection.backup.label(), 140), active).send();
        }
        List<Path> roots = List.copyOf(runtime.coveragePaths(origin.binding()));
        page.text("command_world_coverage", runtime.coverage(sender)).send();
        if (roots.isEmpty()) {
            page.text("command_menu_expired").send();
            return;
        }
        page.action("command_confirm", RESTORE, () -> revalidate(sender, origin, access, RESTORE, selection,
                () -> runtime.restoreSelected(sender, origin.binding(), selection.backup.ref(), roots)))
                .literal("  ", "").action("command_cancel", RESTORE,
                        () -> runtime.messages().send(sender, "command_choice_cancelled")).send();
    }

    private void revalidate(CommandSender sender, Origin origin, CommandAccess access, CommandAccess operation,
                            Selection selection, Runnable submit) {
        Menu menu = menus.open(sender, origin, access);
        CompletableFuture<Backups> current = selection.view.filtered()
                ? CommandCatalog.current(origin, selection.view.viewed())
                : CommandCatalog.flat(origin, origin.binding().choice().target());
        if (selection.originalActive != null) {
            current = current.thenCombine(CommandCatalog.current(origin, null), (all, active) -> {
                if (!selection.originalActive.sameBranchState(active))
                    throw new CompletionException(new InteropWire.Rejection("stale_binding"));
                return all;
            });
        }
        read(menu, current, fresh -> {
            if (!operation.allowed(sender)) {
                runtime.messages().send(sender, "no_permission");
                return;
            }
            if (!selection.view.sameBranchState(fresh) || fresh.entries().stream().noneMatch(entry ->
                    entry.ref().equals(selection.backup.ref()) && entry.usable())) {
                runtime.messages().send(sender, "command_menu_expired");
                return;
            }
            submit.run();
        });
    }

    void checkout(CommandSender sender, String branch) {
        Menu menu = open(sender, CHECKOUT, true);
        if (menu == null) return;
        if (!menu.origin.binding().choice().scope().equals("world")) {
            runtime.messages().send(sender, "command_checkout_direct_required");
            return;
        }
        if (!ensureWorldCapability(menu, "branchCheckout") || !ensureWorldCapability(menu, "restoreSidecar")) return;
        read(menu, CommandCatalog.branches(menu.origin, false), branches -> {
            if (branch.isEmpty()) {
                showBranches(menu, branches, 1, true);
                return;
            }
            var matches = branches.entries().stream()
                    .filter(entry -> entry.id().toString().equalsIgnoreCase(branch) || entry.name().equalsIgnoreCase(branch))
                    .toList();
            if (matches.size() == 1) preview(sender, menu.origin, matches.getFirst());
            else if (matches.isEmpty()) runtime.messages().send(sender, "command_branch_select_exact");
            else showBranches(menu, new Branches(branches.project(), branches.source(), branches.active(),
                    branches.activeName(), matches), 1, true);
        });
    }

    private void lookupCheckout(CommandSender sender, Origin origin, UUID branch) {
        Menu menu = menus.open(sender, origin, CHECKOUT);
        read(menu, CommandCatalog.branches(origin, false), branches -> branches.entries().stream()
                .filter(entry -> entry.id().equals(branch)).findFirst()
                .ifPresentOrElse(entry -> preview(sender, origin, entry),
                        () -> runtime.messages().send(sender, "command_branch_select_exact")));
    }

    private void preview(CommandSender sender, Origin origin, Branch branch) {
        if (branch.update() == null) {
            sender.sendMessage(branchState(sender, branch.state()));
            return;
        }
        Menu menu = menus.open(sender, origin, CHECKOUT);
        read(menu, CommandCatalog.preview(origin, branch), catalog -> {
            Branch target = catalog.entries().getFirst();
            if (target.state().equals("already_current") || !target.switchable() || target.preview().isBlank()) {
                sender.sendMessage(branchState(sender, target.state()));
                return;
            }
            var options = object("branchId", target.id(), "updateId", target.update(), "preview", target.preview());
            String display = clean(target.name(), 140);
            Page page = menus.new Page(menu);
            page.text("command_checkout_preview", branchName(sender, catalog.activeName()), display).send();
            page.text("command_branch_source", clean(catalog.project(), 140), clean(catalog.source(), 140)).send();
            page.text("command_checkout_version", target.version()).send();
            List<Path> roots = List.copyOf(runtime.coveragePaths(origin.binding()));
            page.text("command_world_coverage", runtime.coverage(sender)).send();
            if (roots.isEmpty()) {
                page.text("command_menu_expired").send();
                return;
            }
            page.text("command_checkout_restart").send();
            if (target.state().equals("prepare_required")) page.text("command_checkout_prepare").send();
            page.action("command_confirm", CHECKOUT,
                            () -> runtime.checkoutSelected(sender, origin.binding(), options.deepCopy(), display, roots))
                    .literal("  ", "").action("command_cancel", CHECKOUT,
                            () -> runtime.messages().send(sender, "command_choice_cancelled")).send();
        });
    }

    private Menu open(CommandSender sender, CommandAccess access, boolean requireWorldBinding) {
        Origin origin = menus.origin();
        if (origin.binding() == null || requireWorldBinding && !origin.bound()) {
            runtime.sendRouteProblem(sender);
            return null;
        }
        return menus.open(sender, origin, access);
    }

    private boolean ensureWorldCapability(Menu menu, String capability) {
        if (CommandCatalog.worldOffers(menu.origin, capability)) return true;
        runtime.messages().send(menu.sender, "command_feature_unavailable");
        return false;
    }

    private <T> void read(Menu menu, CompletableFuture<T> future, Consumer<T> success) {
        future.whenComplete((value, error) -> runtime.onMain(() -> {
            if (!menus.live(menu)) return;
            if (error == null) success.accept(value);
            else {
                Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
                if (cause instanceof InteropWire.Rejection rejection && rejection.code().equals("stale_binding"))
                    runtime.messages().send(menu.sender, "command_menu_expired");
                else runtime.messages().send(menu.sender, "command_catalog_failed");
            }
        }));
    }

    private void backupLabel(Page page, Backup backup) {
        String tooltip = clean(backup.ref(), 1024);
        if (!backup.comment().isBlank()) tooltip += "\n" + clean(backup.comment(), 260);
        page.literal("  " + clean(backup.label(), 130), tooltip);
        if (backup.createdAt() != null) page.literal("  " + TIME.withZone(ZoneId.systemDefault()).format(backup.createdAt()), "");
    }

    private void navigation(Page page, Slice slice, CommandAccess access, IntConsumer update) {
        if (slice.pages == 1) return;
        if (slice.page > 1) page.action("command_previous", access, () -> update.accept(slice.page - 1)).literal("  ", "");
        page.text("command_page", slice.page, slice.pages);
        if (slice.page < slice.pages) page.literal("  ", "").action("command_next", access, () -> update.accept(slice.page + 1));
        page.send();
    }

    private String branchName(CommandSender sender, String name) {
        return name.isBlank() ? runtime.messages().text(sender, "command_branch_detached") : clean(name, 140);
    }

    private String scopeName(CommandSender sender, String scope) {
        return switch (scope) {
            case "world" -> runtime.messages().text(sender, "command_scope_world");
            case "container" -> runtime.messages().text(sender, "command_scope_container");
            default -> clean(scope, 28);
        };
    }

    private String branchState(CommandSender sender, String state) {
        String key = switch (state) {
            case "available", "ready", "prepare_required", "already_current", "multiple_tips", "empty_branch",
                 "branch_unavailable", "stale_branch", "plugin_unavailable", "branch_mapping_required",
                 "working_state_conflict" -> "command_branch_state_" + state;
            default -> "command_branch_state_unknown";
        };
        return runtime.messages().text(sender, key);
    }

    static String clean(String value, int limit) {
        var result = new StringBuilder();
        for (int i = 0; i < value.length() && result.length() < limit; ) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isISOControl(cp) || cp == '§' || Character.getType(cp) == Character.FORMAT
                    || cp == 0x2028 || cp == 0x2029) result.append(' ');
            else if (result.length() + Character.charCount(cp) <= limit) result.appendCodePoint(cp);
        }
        return result.toString();
    }
}
