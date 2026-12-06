package com.leafuke.minebackup.plugin.runtime;

import com.google.gson.JsonObject;
import com.leafuke.minebackup.plugin.command.CommandAccess;
import org.bukkit.scheduler.BukkitTask;
import com.leafuke.minebackup.plugin.config.ConfigStore;
import com.leafuke.minebackup.plugin.config.PluginConfig;
import com.leafuke.minebackup.plugin.dedicated.DedicatedRestoreManager;
import com.leafuke.minebackup.plugin.interop.InteropClient;
import com.leafuke.minebackup.plugin.interop.InteropClient.Binding;
import com.leafuke.minebackup.plugin.interop.InteropSnapshot;
import com.leafuke.minebackup.plugin.interop.InteropSnapshot.Ack;
import com.leafuke.minebackup.plugin.logging.AuditLog;
import com.leafuke.minebackup.plugin.message.MessageService;
import com.leafuke.minebackup.plugin.platform.BukkitWorldAccess;
import com.leafuke.minebackup.plugin.runtime.OperationCoordinator.Operation;
import com.leafuke.minebackup.plugin.runtime.OperationCoordinator.Origin;
import com.leafuke.minebackup.plugin.runtime.OperationCoordinator.Outcome;
import com.leafuke.minebackup.plugin.runtime.OperationCoordinator.Phase;
import com.leafuke.minebackup.plugin.runtime.OperationCoordinator.Type;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static com.leafuke.minebackup.plugin.interop.InteropWire.object;
import static com.leafuke.minebackup.plugin.interop.InteropWire.string;

public final class PluginRuntime implements Listener, InteropClient.Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final Path cwd = Path.of("").toAbsolutePath().normalize();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2,
            task -> daemon(task, "minebackup-timer"));
    private final ExecutorService io = Executors.newFixedThreadPool(2, task -> daemon(task, "minebackup-io"));
    private final ConfigStore store;
    private final AuditLog audit;
    private final MessageService messages;
    private final BukkitWorldAccess platform;
    private final WorldSaveController saves;
    private final OperationCoordinator operations = new OperationCoordinator(scheduler);
    private final DedicatedRestoreManager dedicated;
    private final AutoBackupScheduler auto;
    private final InteropClient link;
    private final ExecutorService configIO = Executors.newSingleThreadExecutor(task -> daemon(task, "minebackup-config"));
    private final Set<CompletableFuture<?>> gameCallbacks = ConcurrentHashMap.newKeySet();
    private BukkitTask worldRetry;
    private String rootProblem = "";
    private volatile PluginConfig config;
    private volatile Request active;
    private volatile boolean closed;
    private volatile boolean stopping;
    private DedicatedRestoreManager.InteropHandoff prepared;

    // Request ownership stays on the Bukkit thread. Workers only inspect identity and liveness.
    private static final class Request {
        final Operation op;
        final Binding binding;
        final String kind;
        final JsonObject options;
        final CommandSender sender;
        final CommandAccess permission;
        final PluginConfig config;
        final List<Path> roots;
        final CompletableFuture<Void> finished = new CompletableFuture<>();
        UUID frozenStep;
        boolean submitted;

        Request(Operation op, Binding binding, String kind, JsonObject options, CommandSender sender,
                CommandAccess permission, PluginConfig config, List<Path> roots) {
            this.op = op;
            this.binding = binding;
            this.kind = kind;
            this.options = options.deepCopy();
            this.sender = sender;
            this.permission = permission;
            this.config = config;
            this.roots = List.copyOf(roots);
        }

        boolean cloud() { return kind.equals("cloudUpload") || kind.equals("cloudHistoryPull"); }
    }

    public PluginRuntime(JavaPlugin plugin) throws IOException {
        this.plugin = plugin;
        Path data = plugin.getDataFolder().toPath();
        store = new ConfigStore(data, plugin.getLogger());
        config = store.load();
        messages = new MessageService(plugin, config.localization());
        platform = new BukkitWorldAccess(plugin);
        saves = new WorldSaveController(platform, scheduler, Duration.ofSeconds(config.backup().freezeTimeoutSeconds()));
        dedicated = new DedicatedRestoreManager(data.resolve("restart"), io, plugin.getLogger());
        audit = new AuditLog(data, plugin.getLogger(), config.logging());
        auto = new AutoBackupScheduler(scheduler, generation ->
                main(() -> scheduledBackup(generation)).thenCompose(future -> future));
        link = new InteropClient(data.resolve("interop-v3"), this);
        link.checkOperationBusy(operations::isBusy);
    }

    public void start() {
        dedicated.loadLastResult();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        refreshWorld();
        worldRetry = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (link.world() == null) refreshWorld();
        }, 100L, 100L);
        applySchedule(config.autoBackup());
    }

    public InteropClient link() { return link; }
    public MessageService messages() { return messages; }
    public PluginConfig config() { return config; }


    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    public void onMain(Runnable task) {
        if (!closed) platform.executeMain(() -> { if (!closed) task.run(); });
    }

    private <T> CompletableFuture<T> main(Supplier<T> task) {
        var result = new CompletableFuture<T>();
        gameCallbacks.add(result);
        result.whenComplete((ignored, error) -> gameCallbacks.remove(result));
        if (closed) {
            result.completeExceptionally(new IllegalStateException("plugin_closed"));
            return result;
        }
        try {
            platform.executeMainForSave(() -> {
                try {
                    if (closed) throw new IllegalStateException("plugin_closed");
                    result.complete(task.get());
                } catch (RuntimeException error) {
                    result.completeExceptionally(error);
                }
            });
        } catch (RuntimeException error) {
            result.completeExceptionally(error);
        }
        return result;
    }

    private boolean authorized(CommandSender sender, CommandAccess access) {
        return !closed && !stopping && CommandAccess.isCurrent(sender) && access.allowed(sender);
    }

    private boolean permitted(CommandSender sender, CommandAccess access) {
        if (authorized(sender, access)) return true;
        if (CommandAccess.isCurrent(sender)) messages.send(sender, "no_permission");
        return false;
    }

    private void refreshWorld() {
        if (closed || stopping) return;
        Path root;
        try {
            root = platform.managedWorldRoot();
            rootProblem = "";
        } catch (RuntimeException unavailable) {
            root = null;
            String detail = reason(unavailable);
            if (!detail.equals(rootProblem)) plugin.getLogger().warning("Managed world unavailable: " + detail);
            rootProblem = detail;
        }
        if (Objects.equals(root, link.world() == null ? null : link.world().path())) return;
        if (active != null) finish(active, active.submitted ? Outcome.UNCERTAIN : Outcome.CANCELLED, "world_changed");
        if (root == null) link.leave(false);
        else link.enter(root, true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void loaded(WorldLoadEvent event) { Bukkit.getScheduler().runTask(plugin, this::refreshWorld); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void unloaded(WorldUnloadEvent event) { Bukkit.getScheduler().runTask(plugin, this::refreshWorld); }

    public String coverage(CommandSender sender) {
        Binding b = link.binding();
        if (b == null) return messages.text(sender, "scope_unbound");
        try {
            Path root = b.world().path();
            var covered = new ArrayList<String>();
            var other = new ArrayList<String>();
            for (Path dir : platform.loadedWorldDirectories()) {
                (dir.startsWith(root) ? covered : other).add(dir.toString());
            }
            return messages.text(sender, b.choice().scope().equals("world") ? "scope_world" : "scope_container",
                    b.choice().display(), root, String.join(", ", covered),
                    other.isEmpty() ? messages.text(sender, "state_none") : String.join(", ", other));
        } catch (RuntimeException unavailable) {
            return messages.text(sender, "scope_unavailable", reason(unavailable));
        }
    }

    public String coverage() { return coverage(Bukkit.getConsoleSender()); }

    private Request begin(Type type, String kind, Binding binding, String target, JsonObject options,
                          CommandSender sender, CommandAccess access) {
        Origin origin = sender == null ? Origin.AUTO : sender instanceof Player ? Origin.PLAYER : Origin.CONSOLE;
        var op = operations.begin(type, origin, sender == null ? "scheduler" : sender.getName(), target);
        if (op.isEmpty()) {
            if (sender != null) messages.send(sender, "busy");
            return null;
        }
        return track(op.get(), binding, kind, options, sender, access, List.of());
    }

    private Request track(Operation op, Binding b, String kind, JsonObject options, CommandSender sender,
                          CommandAccess access, List<Path> roots) {
        Request r = new Request(op, b, kind, options, sender, access, config, roots);
        active = r;
        saves.setFreezeTimeout(Duration.ofSeconds(r.config.backup().freezeTimeoutSeconds()));
        audit.operation(op, "begin", kind);
        return r;
    }

    public void save(CommandSender sender) {
        if (!permitted(sender, CommandAccess.SAVE)) return;
        Request r = begin(Type.SAVE, "save", null, "loaded worlds", object(), sender, CommandAccess.SAVE);
        if (r == null) return;
        notice(r, false, "save_started");
        operations.transition(r.op.id(), Phase.SAVING);
        saves.saveOnly().whenComplete((roots, error) -> onMain(() -> {
            if (active != r) return;
            if (error != null) finish(r, Outcome.FAILED, reason(error));
            else {
                notice(r, false, "save_success", roots.size());
                finish(r, Outcome.SUCCESS, "");
                if (link.world() == null) refreshWorld();
            }
        }));
    }

    private boolean canRoute(CommandSender sender, Binding b, String capability, boolean requireWorld) {
        if (b != null && link.binding() == b && b.id() != null
                && (!requireWorld || b.choice().scope().equals("world"))
                && b.choice().capabilities().contains(capability)) return true;
        if (sender != null) sendRouteProblem(sender);
        return false;
    }

    private String routeProblemKey() {
        return link.binding() == null ? messages.linkKey(link.status().code()) : "command_feature_unavailable";
    }

    public void sendRouteProblem(CommandSender sender) {
        messages.send(sender, routeProblemKey());
    }

    private String projectStatus(CommandSender sender, InteropClient.Status status) {
        String detail = status.detail().isBlank() ? "" : " · " + status.detail();
        return messages.text(sender, "project_status", messages.text(sender, messages.linkKey(status.code())), detail);
    }

    public void backupCurrent(CommandSender sender, String comment) {
        if (permitted(sender, CommandAccess.BACKUP)) currentBackup(sender, comment, 0);
    }

    private CompletableFuture<Void> currentBackup(CommandSender sender, String comment, long generation) {
        if (operations.isBusy()) {
            if (sender != null) messages.send(sender, "busy");
            return CompletableFuture.completedFuture(null);
        }
        // A project can be added to an already-running backend without changing its discovery record.
        var world = link.world();
        return link.refresh()
                .exceptionally(error -> new InteropClient.Status("unverified", "", List.of()))
                .thenCompose(status -> {
                    Binding selected = link.binding();
                    return main(() -> {
                        if (closed || stopping || link.world() != world
                                || (sender == null ? !auto.current(generation) : !authorized(sender, CommandAccess.BACKUP))) {
                            return CompletableFuture.<Void>completedFuture(null);
                        }
                        if (!"connected".equals(status.code()) || selected == null || selected != link.binding()) {
                            String key = world == null ? "scope_unbound" : messages.linkKey(status.code());
                            if ("connected".equals(status.code())) key = "link.stale_binding";
                            return skipBackup(sender, key);
                        }
                        return submitCurrentBackup(sender, comment, selected);
                    });
                }).thenCompose(finished -> finished);
    }

    private CompletableFuture<Void> skipBackup(CommandSender sender, String reason) {
        if (sender == null) announce(false, "auto_skipped", new Localized(reason));
        else messages.send(sender, reason);
        return CompletableFuture.completedFuture(null);
    }

    private CompletableFuture<Void> submitCurrentBackup(CommandSender sender, String comment, Binding b) {
        if (!canRoute(null, b, "backup", true)) return skipBackup(sender, routeProblemKey());
        Request r = begin(Type.CURRENT_BACKUP, "backup", b, b.choice().target(), comment(comment), sender, CommandAccess.BACKUP);
        if (r == null) return CompletableFuture.completedFuture(null);
        submit(r);
        return r.finished;
    }

    private static JsonObject comment(String value) {
        return value == null || value.isBlank() ? object() : object("comment", value);
    }

    public void targetBackup(CommandSender sender, String configId, String folder, String comment) {
        if (!permitted(sender, CommandAccess.TARGET_BACKUP)) return;
        Binding b = link.binding();
        if (!canRoute(sender, b, "backup", false)) return;
        link.catalog(b, "targets", object("configRef", configId)).whenComplete((rows, error) -> onMain(() -> {
            if (!authorized(sender, CommandAccess.TARGET_BACKUP) || link.binding() != b) return;
            if (error != null) { messages.send(sender, "request_failed", reason(error)); return; }
            String target;
            try {
                var byName = new ArrayList<String>();
                var exact = new ArrayList<String>();
                for (var item : rows) {
                    JsonObject row = item.getAsJsonObject();
                    String ref = string(row, "targetRef");
                    if (ref.equals(folder)) exact.add(ref);
                    if (string(row, "label").equals(folder)) byName.add(ref);
                }
                List<String> matches = exact.isEmpty() ? byName : exact;
                if (matches.size() != 1) throw new IOException("target_not_unique");
                target = matches.getFirst();
            } catch (IOException | RuntimeException invalid) {
                messages.send(sender, "request_failed", reason(invalid));
                return;
            }
            var options = comment(comment);
            options.addProperty("explicitTarget", true);
            Request r = begin(Type.TARGET_BACKUP, "backup", b, target, options, sender, CommandAccess.TARGET_BACKUP);
            if (r != null) submit(r);
        }));
    }

    public void cloudUpload(CommandSender sender, Binding b, String ref) {
        if (ref != null && !ref.isBlank()) cloud(sender, b, CommandAccess.CLOUD_UPLOAD, Type.CLOUD_UPLOAD,
                "cloudUpload", object("backupRef", ref));
    }

    public void cloudHistory(CommandSender sender, Binding b) {
        cloud(sender, b, CommandAccess.CLOUD_HISTORY, Type.CLOUD_HISTORY, "cloudHistoryPull", object());
    }

    private void cloud(CommandSender sender, Binding b, CommandAccess access, Type type, String kind, JsonObject options) {
        if (!permitted(sender, access) || !canRoute(sender, b, kind, true)) return;
        Request r = begin(type, kind, b, b.choice().target(), options, sender, access);
        if (r != null) submit(r);
    }

    private void submit(Request r) {
        if (active != r || closed || stopping) return;
        if (link.binding() != r.binding || (r.sender != null && !authorized(r.sender, r.permission))) {
            finish(r, Outcome.CANCELLED, "stale_request");
            return;
        }
        r.submitted = true;
        boundObservation(r);
        operations.transition(r.op.id(), Phase.WAITING_BACKEND);
        audit.operation(r.op, "submit", r.binding.endpoint().domain().toString());
        if (r.cloud()) cloudNotice(r, r.kind.equals("cloudUpload") ? "cloud_upload_started" : "cloud_history_started");
        else notice(r, false, "v3_submitted", r.binding.choice().display(), r.op.id());
        link.submit(r.binding, r.op.id(), r.kind, r.op.target(), r.options, () -> main(() -> active == r
                && !stopping && (r.sender == null || authorized(r.sender, r.permission))).get(3, TimeUnit.SECONDS))
                .whenComplete((receipt, error) -> onMain(() -> {
            if (active != r || error == null) return;
            // The interop client retains ambiguous submissions for read-only observation.
            finish(r, Outcome.FAILED, reason(error));
        }));
    }


    public void restoreSelected(CommandSender sender, Binding b, String ref, List<Path> previewRoots) {
        if (ref != null && !ref.isBlank()) beginWorldChange(sender, b, Type.RESTORE, "restore",
                CommandAccess.RESTORE, object("backupRef", ref), ref, previewRoots);
    }

    public void checkoutSelected(CommandSender sender, Binding b, JsonObject options, String display, List<Path> previewRoots) {
        try {
            com.leafuke.minebackup.plugin.interop.InteropWire.uuid(options, "branchId");
            com.leafuke.minebackup.plugin.interop.InteropWire.uuid(options, "updateId");
            string(options, "preview");
        } catch (IOException | RuntimeException invalid) {
            messages.send(sender, "request_failed", "invalid_preview");
            return;
        }
        beginWorldChange(sender, b, Type.CHECKOUT, "checkout", CommandAccess.CHECKOUT, options, display, previewRoots);
    }

    private void beginWorldChange(CommandSender sender, Binding b, Type type, String kind,
                                  CommandAccess access, JsonObject options, String display, List<Path> previewRoots) {
        if (!permitted(sender, access) || !canRoute(sender, b, "restoreSidecar", true)
                || (type == Type.CHECKOUT && !canRoute(sender, b, "branchCheckout", true))) return;
        PluginConfig current = config;
        CompletableFuture.supplyAsync(() -> dedicated.availability(current.dedicatedRestore(), cwd), io)
                .whenComplete((available, error) -> onMain(() -> {
                    if (!authorized(sender, access) || link.binding() != b) return;
                    if (error != null || !available.available() || !config.dedicatedRestore().equals(current.dedicatedRestore())) {
                        messages.send(sender, "restore_unavailable", error != null ? reason(error)
                                : !available.available() ? available.reason() : "configuration_changed");
                        return;
                    }
                    List<Path> roots;
                    try { roots = checkedRoots(b); }
                    catch (RuntimeException invalid) { messages.send(sender, "restore_unavailable", reason(invalid)); return; }
                    if (!Set.copyOf(roots).equals(Set.copyOf(previewRoots))) {
                        messages.send(sender, "restore_unavailable", "world_changed");
                        return;
                    }
                    int seconds = current.restore().countdownSeconds();
                    var op = operations.beginCountdown(type, sender instanceof Player ? Origin.PLAYER : Origin.CONSOLE,
                            sender.getName(), b.choice().target(), seconds, id -> onMain(() -> submitCountdown(id)));
                    if (op.isEmpty()) { messages.send(sender, "busy"); return; }
                    Request r = track(op.get(), b, kind, options, sender, access, roots);
                    sender.sendMessage(coverage(sender));
                    messages.send(sender, "selected_change", display);
                    announce(true, "change_countdown", seconds);
                    messages.send(sender, "restore_controls");
                    for (int left : List.of(5, 3, 2, 1)) {
                        if (seconds > left) scheduler.schedule(() -> onMain(() -> {
                            if (active == r && !r.submitted && operations.active()
                                    .filter(value -> value.phase() == Phase.COUNTDOWN).isPresent())
                                announce(true, "change_tick", left);
                        }), seconds - left, TimeUnit.SECONDS);
                    }
                    if (seconds == 0) operations.confirmRestore();
                }));
    }

    public List<Path> coveragePaths(Binding b) {
        if (b == null || link.binding() != b) return List.of();
        try { return checkedRoots(b); } catch (RuntimeException unavailable) { return List.of(); }
    }

    private List<Path> checkedRoots(Binding b) {
        if (!platform.managedWorldRoot().equals(b.world().path())) throw new IllegalStateException("world_changed");
        List<Path> loaded = platform.loadedWorldDirectories();
        if (loaded.isEmpty()) throw new IllegalStateException("world_paths_unavailable");
        var roots = new java.util.LinkedHashSet<Path>();
        roots.add(b.world().path());
        roots.addAll(loaded);
        return List.copyOf(roots);
    }

    private boolean sameRoots(Request request) {
        try { return Set.copyOf(request.roots).equals(Set.copyOf(checkedRoots(request.binding))); }
        catch (RuntimeException invalid) { return false; }
    }

    private void submitCountdown(UUID id) {
        Request r = active;
        if (r == null || !r.op.id().equals(id)) return;
        if (!sameRoots(r)) { finish(r, Outcome.CANCELLED, "world_changed"); return; }
        submit(r);
    }

    public void confirmRestore(CommandSender sender) {
        if (!permitted(sender, CommandAccess.RESTORE_CONFIRM)) return;
        if (active != null && active.op.type() == Type.CHECKOUT && !permitted(sender, CommandAccess.CHECKOUT)) return;
        if (!operations.confirmRestore()) messages.send(sender, "no_pending_restore");
    }

    public void cancelRestore(CommandSender sender) {
        if (!permitted(sender, CommandAccess.RESTORE_CANCEL)) return;
        Request r = active;
        if (r != null && r.op.type() == Type.CHECKOUT && !permitted(sender, CommandAccess.CHECKOUT)) return;
        if (r != null && operations.cancelPendingRestore()) {
            audit.operation(r.op, "cancelled", sender.getName());
            active = null;
            r.finished.complete(null);
            announce(true, "change_cancelled");
        } else messages.send(sender, "no_pending_restore");
    }

    @Override
    public void snapshot(InteropSnapshot value, Binding visible) {
        onMain(() -> {
            Request r = active;
            if (r == null || !r.op.id().equals(value.operation()) || r.binding != visible
                    || !r.kind.equals(value.kind()) || !r.op.target().equals(value.target())) return;
            if ("unresolved".equals(value.state()) || value.recoveryPending()) {
                finish(r, Outcome.UNCERTAIN, "result_unknown");
                return;
            }
            if (!"finished".equals(value.state()) || value.result() == null || stopping) return;
            try {
                var receipt = ServerReceipt.read(value, r.options);
                if (InteropSnapshot.changesWorld(r.kind) && ("waiting".equals(value.followUp())
                        || value.followUp() == null && "eligible".equals(value.reopen()))) return;
                if (r.cloud() && r.sender != null && authorized(r.sender, r.permission))
                    receipt.describe(messages, r.sender);
                if (value.result().has("updatedFiles"))
                    notice(r, false, "copy_file_count", value.result().get("updatedFiles").getAsInt());
                if (value.result().has("verified") && value.result().get("verified").getAsBoolean())
                    notice(r, false, "copy_verified");
                if (value.warnings()) notice(r, false, "v3_warnings", value.operation());
                finish(r, receipt.outcome(), receipt.detail());
            } catch (IOException | RuntimeException invalid) {
                finish(r, Outcome.UNCERTAIN, reason(invalid));
            }
        });
    }

    @Override
    public void unconfirmed(UUID id, boolean worldChange) {
        onMain(() -> {
            if (active != null && active.op.id().equals(id) && !stopping)
                finish(active, Outcome.UNCERTAIN, "result_unknown");
        });
    }

    @Override
    public void receiptMissing(UUID id, Binding b, String kind, String target) {
        onMain(() -> {
            Request r = active;
            if (r != null && r.op.id().equals(id) && r.binding == b) {
                audit.operation(r.op, "receipt_missing", b.endpoint().domain().toString());
                if (r.cloud()) cloudNotice(r, "cloud_pending");
                else notice(r, false, "receipt_missing", id);
            }
        });
    }

    @Override
    public CompletionStage<Ack> perform(Binding b, InteropSnapshot snapshot, long deadline, BooleanSupplier live) {
        return main(() -> performOnMain(b, snapshot, deadline, live)).thenCompose(future -> future);
    }

    private CompletionStage<Ack> performOnMain(Binding b, InteropSnapshot s, long deadline, BooleanSupplier live) {
        var action = s.step();
        if (closed || stopping || !live.getAsBoolean() || System.nanoTime() >= deadline || link.binding() != b
                || b.id() == null || !action.target().equals(b.choice().target())
                || !b.world().session().equals(action.session())) return ack("abandoned");
        Request r = active;
        if (r == null) {
            // External restore/backup is admitted by the backend bound to this server session.
            // A checkout needs the exact preview and confirmation stored by our local command.
            boolean backup = s.kind().equals("backup") || s.kind().equals("backupAll");
            boolean restore = s.kind().equals("restore") && action.kind().equals("saveAndExit");
            if ((!backup && !restore) || !s.target().equals(b.choice().target())
                    || !canRoute(null, b, restore ? "restoreSidecar" : "backup", true)) return ack("abandoned");
            List<Path> roots = restore ? checkedRoots(b) : List.of();
            var adopted = operations.adopt(s.operation(), restore ? Type.RESTORE : Type.CURRENT_BACKUP, s.target());
            if (adopted.isEmpty()) return ack("abandoned");
            r = track(adopted.get(), b, s.kind(), object(), null, null, roots);
            r.submitted = true;
            boundObservation(r);
            if (restore) Bukkit.getConsoleSender().sendMessage(coverage(Bukkit.getConsoleSender()));
        }
        if (r.binding != b || !r.op.id().equals(s.operation()) || !r.kind.equals(s.kind())
                || !r.op.target().equals(s.target()) || !r.submitted) return ack("abandoned");
        Request owner = r;
        BooleanSupplier current = () -> !closed && !stopping && active == owner && live.getAsBoolean()
                && link.binding() == b && System.nanoTime() < deadline;
        switch (action.kind()) {
            case "saveAndFreeze" -> {
                if (!s.kind().equals("backup") && !s.kind().equals("backupAll")) return ack("abandoned");
                if (r.frozenStep != null && !r.frozenStep.equals(action.id())) return ack("abandoned");
                r.frozenStep = action.id();
                operations.transition(r.op.id(), Phase.SAVING);
                notice(r, false, saves.supportsHotSave() ? "hot_preparing" : "hot_unavailable");
                return saves.prepareHotSave(action.id(), deadline, current).thenApply(result -> Ack.of(result.outcome()));
            }
            case "thaw" -> {
                if (!action.releases().equals(r.frozenStep)) return CompletableFuture.completedFuture(new Ack("thawed", false, null));
                var result = saves.thaw(action.releases());
                r.frozenStep = null;
                operations.transition(r.op.id(), Phase.WAITING_BACKEND);
                return CompletableFuture.completedFuture(new Ack("thawed", result.continuous(), null));
            }
            case "saveAndExit" -> {
                if (!InteropSnapshot.changesWorld(s.kind()) || !s.target().equals(b.choice().target())
                        || (s.kind().equals("checkout") && r.op.type() != Type.CHECKOUT)
                        || !sameRoots(r) || saves.status().frozen()) return ack("failed");
                return prepareExit(r, s, deadline, current);
            }
            default -> { return ack("abandoned"); }
        }
    }

    private static CompletableFuture<Ack> ack(String outcome) {
        return CompletableFuture.completedFuture(Ack.of(outcome));
    }

    private CompletionStage<Ack> prepareExit(Request r, InteropSnapshot s, long deadline, BooleanSupplier live) {
        var answer = new CompletableFuture<Ack>();
        operations.transition(r.op.id(), Phase.SAVING);
        announce(true, "change_preparing");
        saves.saveOnly().thenCompose(ignored -> {
            if (!live.getAsBoolean()) return CompletableFuture.failedFuture(new IllegalStateException("step_expired"));
            return dedicated.prepareV3Async(r.config.dedicatedRestore(), cwd, r.roots, r.binding, s, deadline, live);
        }).whenCompleteAsync((handoff, error) -> {
            if (error != null || handoff == null || !handoff.accepted()) {
                audit.operation(r.op, "handoff_declined", error != null ? reason(error) : handoff == null ? "no_child" : handoff.reason());
                answer.complete(Ack.of("failed"));
                return;
            }
            synchronized (this) {
                if (!live.getAsBoolean() || prepared != null) {
                    handoff.abort();
                    answer.complete(Ack.of("abandoned"));
                    return;
                }
                prepared = handoff;
            }
            if (!live.getAsBoolean() || !handoff.commit()) {
                discard(handoff);
                answer.complete(Ack.of("failed"));
                return;
            }
            main(() -> {
                if (!live.getAsBoolean() || !sameRoots(r) || !handoff.child().isAlive()) return false;
                stopping = true;
                operations.transition(r.op.id(), Phase.SIDECAR_HANDOFF);
                audit.operation(r.op, "handoff_committed", handoff.id().toString());
                try {
                    announce(true, "change_stopping");
                    link.leave(true);
                    platform.disconnectPlayersAndShutdown(player -> messages.text(player, "change_kick"));
                    answer.complete(Ack.sidecarOwned());
                    return true;
                } catch (RuntimeException failure) {
                    stopping = false;
                    link.leave(false);
                    finish(r, Outcome.UNCERTAIN, reason(failure));
                    refreshWorld();
                    return false;
                }
            }).whenCompleteAsync((stopped, failure) -> {
                if (!Boolean.TRUE.equals(stopped)) {
                    discard(handoff);
                    answer.complete(Ack.of("abandoned"));
                }
            }, io);
        }, io);
        return answer;
    }

    private synchronized void discard(DedicatedRestoreManager.InteropHandoff handoff) {
        if (stopping && prepared == handoff) return;
        if (prepared == handoff) prepared = null;
        handoff.abort();
    }

    private void boundObservation(Request r) {
        var timeout = scheduler.schedule(() -> onMain(() -> {
            if (active == r && !stopping) finish(r, Outcome.UNCERTAIN, "observation_deadline");
        }), r.config.dedicatedRestore().operationTimeoutSeconds(), TimeUnit.SECONDS);
        r.finished.whenComplete((done, error) -> timeout.cancel(false));
    }


    public void observe(CommandSender sender, UUID domain, UUID operation) {
        if (!permitted(sender, CommandAccess.CLOUD_STATUS)) return;
        Binding b = link.binding();
        if (b == null || !b.endpoint().domain().equals(domain)) {
            messages.send(sender, "minebackup.cloud.unknown");
            return;
        }
        link.observe(domain, operation).whenComplete((s, error) -> onMain(() -> {
            if (!authorized(sender, CommandAccess.CLOUD_STATUS) || link.binding() != b) return;
            if (error != null || s == null || !s.operation().equals(operation)
                    || !s.target().equals(b.choice().target())
                    || !Set.of("cloudUpload", "cloudHistoryPull").contains(s.kind())
                    || !authorized(sender, s.kind().equals("cloudUpload") ? CommandAccess.CLOUD_UPLOAD : CommandAccess.CLOUD_HISTORY)) {
                messages.send(sender, "minebackup.cloud.unknown");
                return;
            }
            try {
                String status = s.result() == null ? s.state() : string(s.result(), "outcome");
                messages.send(sender, "minebackup.cloud.completion", b.choice().label(),
                        messages.text(sender, "minebackup.cloud.outcome." + status));
                if (s.result() != null) {
                    var receipt = ServerReceipt.read(s, object());
                    receipt.describe(messages, sender);
                    if (receipt.outcome() == Outcome.FAILED) messages.send(sender, "minebackup.cloud.operation_failed");
                }
            } catch (IOException | RuntimeException invalid) {
                messages.send(sender, "minebackup.cloud.unknown");
            }
        }));
    }

    public void fixProject(CommandSender sender, String key) { fixProject(sender, key, ""); }

    public void fixProject(CommandSender sender, String key, String scope) {
        if (!permitted(sender, CommandAccess.STATUS_FIX)) return;
        var world = link.world();
        if (world == null || operations.isBusy()) {
            messages.send(sender, world == null ? "scope_unbound" : "busy");
            return;
        }
        boolean clear = key == null || key.isBlank();
        link.choose(world, clear ? InteropClient.Selection.ASK : InteropClient.Selection.FIX,
                        clear ? "" : key, scope, () -> main(() -> authorized(sender, CommandAccess.STATUS_FIX))
                                .get(3, TimeUnit.SECONDS))
                .whenComplete((status, error) -> onMain(() -> {
                    if (!authorized(sender, CommandAccess.STATUS_FIX) || link.world() != world) return;

                    if (error != null) messages.send(sender, "request_failed", reason(error));
                    else sender.sendMessage(projectStatus(sender, status));
                }));
    }

    private void applySchedule(PluginConfig.AutoBackup schedule) {
        if (schedule.enabled()) auto.start(schedule.intervalMinutes());
        else auto.stop();
    }

    private CompletableFuture<Void> scheduledBackup(long generation) {
        if (closed || stopping || !auto.current(generation)) return CompletableFuture.completedFuture(null);
        if (config.autoBackup().mode() == PluginConfig.AutoMode.REMIND) {
            announce(false, "auto_reminder");
            return CompletableFuture.completedFuture(null);
        }
        return currentBackup(null, "", generation);
    }

    public void startAutoBackup(CommandSender sender, int minutes, boolean remind) {
        CommandAccess access = remind ? CommandAccess.AUTO_REMIND : CommandAccess.AUTO_START;
        if (!permitted(sender, access)) return;
        if (minutes < 1 || minutes > PluginConfig.MAX_AUTO_BACKUP_INTERVAL_MINUTES) {
            messages.send(sender, "invalid_minutes_range", PluginConfig.MAX_AUTO_BACKUP_INTERVAL_MINUTES);
            return;
        }
        updateConfiguration(sender, access, () -> store.setAutoBackup(minutes,
                        remind ? PluginConfig.AutoMode.REMIND : PluginConfig.AutoMode.BACKUP),
                remind ? "auto_remind_started" : "auto_started", minutes);
    }

    public void stopAutoBackup(CommandSender sender) {
        if (permitted(sender, CommandAccess.AUTO_STOP))
            updateConfiguration(sender, CommandAccess.AUTO_STOP, () -> store.setAutoBackupInterval(0), "auto_stopped");
    }

    public void autoStatus(CommandSender sender) {
        if (permitted(sender, CommandAccess.AUTO_STATUS)) sender.sendMessage(scheduleStatus(sender));
    }

    private String scheduleStatus(CommandSender sender) {
        var status = auto.status();
        String value = !status.enabled() ? messages.text(sender, "state_disabled")
                : messages.text(sender, "auto_plan", messages.text(sender, config.autoBackup().mode() == PluginConfig.AutoMode.REMIND
                        ? "auto_mode_remind" : "auto_mode_backup"), status.intervalMinutes(),
                        status.nextRun().map(Object::toString).orElseGet(() -> messages.text(sender, "auto_in_progress")));
        return messages.text(sender, "status_auto", value);
    }

    public void reload(CommandSender sender) {
        if (permitted(sender, CommandAccess.RELOAD))
            updateConfiguration(sender, CommandAccess.RELOAD, store::load, "reload_success");
    }

    private void updateConfiguration(CommandSender sender, CommandAccess access, Callable<PluginConfig> change,
                                     String success, Object... arguments) {
        configIO.execute(() -> {
            try {
                if (!main(() -> authorized(sender, access)).get(3, TimeUnit.SECONDS)) return;
                PluginConfig previous = config;
                PluginConfig next = change.call();
                if (!previous.logging().equals(next.logging())) audit.reconfigure(next.logging());
                main(() -> {
                    config = next;
                    messages.configure(next.localization());
                    if (active == null) saves.setFreezeTimeout(Duration.ofSeconds(next.backup().freezeTimeoutSeconds()));
                    if (!next.autoBackup().equals(previous.autoBackup())) applySchedule(next.autoBackup());
                    if (access == CommandAccess.RELOAD) {
                        refreshWorld();
                        link.refresh();
                    }
                    if (authorized(sender, access)) messages.send(sender, success, arguments);
                    return true;
                }).get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                onMain(() -> {
                    if (authorized(sender, access)) messages.send(sender, "request_failed", reason(error));
                });
            }
        });
    }

    public List<String> status(CommandSender sender) {
        var lines = new ArrayList<String>();
        lines.add(messages.text(sender, "status_title"));
        lines.add(messages.text(sender, "status_version", plugin.getDescription().getVersion()));
        var info = link.status();
        lines.add(projectStatus(sender, info));
        var pinned = link.preference();
        lines.add(messages.text(sender, "fixed_source", pinned.fixed() ? pinned.pinnedLabel() : messages.text(sender, "state_none")));
        var operation = operations.active();
        lines.add(messages.text(sender, "status_operation", operation.map(op ->
                messages.text(sender, "status_operation_active",
                        messages.text(sender, "operation_" + op.type().name().toLowerCase(Locale.ROOT)),
                        messages.text(sender, "phase_" + op.phase().name().toLowerCase(Locale.ROOT)), op.id()))
                .orElseGet(() -> messages.text(sender, "state_idle"))));
        operations.lastResult().ifPresent(last -> lines.add(messages.text(sender, "last_operation",
                last.operation().id(), messages.text(sender, "outcome_" + last.outcome().name().toLowerCase(Locale.ROOT)))));
        lines.add(messages.text(sender, "status_autosave", messages.text(sender, saves.status().frozen() ? "state_frozen" : "state_normal")));
        if (!saves.supportsHotSave()) lines.add(messages.text(sender, "hot_unavailable"));
        if (link.binding() != null) lines.add(coverage(sender));
        lines.add(scheduleStatus(sender));
        lines.add(messages.text(sender, "status_sidecar", dedicated.lastResult().map(last ->
                last.state().name() + " · " + last.requestId()).orElseGet(() -> messages.text(sender, "state_none"))));
        return List.copyOf(lines);
    }

    private void finish(Request r, Outcome outcome, String detail) {
        if (active != r || !operations.complete(r.op.id(), outcome, detail)) return;
        active = null;
        if (r.frozenStep != null) saves.unfreeze(r.frozenStep);
        audit.operation(r.op, outcome.name(), detail);
        if (r.cloud()) {
            if (outcome == Outcome.UNCERTAIN) cloudNotice(r, "cloud_pending");
            else {
                notice(r, false, "minebackup.cloud.completion", r.binding.choice().label(), msgOutcome(outcome));
                if (outcome == Outcome.FAILED) {
                    notice(r, false, messages.hasLinkMessage(detail) ? messages.linkKey(detail)
                            : "minebackup.cloud.operation_failed");
                }
            }
        } else if (!r.kind.equals("save") || outcome != Outcome.SUCCESS) {
            Object info = detail.isEmpty() ? r.op.id() : detail;
            if (outcome != Outcome.SUCCESS && messages.hasLinkMessage(detail)) {
                info = new Localized(messages.linkKey(detail));
            }
            notice(r, false, "v3_result", msgOutcome(outcome), info);
        }
        r.finished.complete(null);
    }

    private void cloudNotice(Request request, String key) {
        CommandSender sender = request.sender;
        if (sender == null || !authorized(sender, request.permission)) return;
        messages.cloudTask(sender, messages.text(sender, key, request.binding.choice().label()),
                request.binding.endpoint().domain(), request.op.id(), authorized(sender, CommandAccess.CLOUD_STATUS));
    }

    private record Localized(String key) {}
    private static Localized msgOutcome(Outcome value) { return new Localized("outcome_" + value.name().toLowerCase(Locale.ROOT)); }

    private String render(CommandSender receiver, String key, Object[] values) {
        Object[] localized = values.clone();
        for (int i = 0; i < localized.length; i++) {
            if (localized[i] instanceof Localized translated) localized[i] = messages.text(receiver, translated.key());
        }
        return messages.text(receiver, key, localized);
    }

    private void notice(Request r, boolean required, String key, Object... args) {
        // Cloud receipts, explicit targets and checkout selections are operator-private.
        boolean restricted = r.cloud() || r.op.type() == Type.TARGET_BACKUP || r.op.type() == Type.CHECKOUT;
        if (required || (!restricted && config.general().broadcastOperations())) {
            platform.broadcast(sender -> render(sender, key, args));
        } else if (r.sender != null && authorized(r.sender, r.permission)) {
            r.sender.sendMessage(render(r.sender, key, args));
        } else if (r.sender == null) {
            CommandSender console = Bukkit.getConsoleSender();
            console.sendMessage(render(console, key, args));
        }
    }

    private void announce(boolean required, String key, Object... args) {
        if (required || config.general().broadcastOperations()) platform.broadcast(sender -> render(sender, key, args));
        else {
            CommandSender console = Bukkit.getConsoleSender();
            console.sendMessage(render(console, key, args));
        }
    }

    private static String reason(Throwable error) {
        while ((error instanceof CompletionException || error instanceof java.util.concurrent.ExecutionException)
                && error.getCause() != null) error = error.getCause();
        String value = error.getMessage();
        return value == null ? error.getClass().getSimpleName() : value.replace('\r',' ').replace('\n',' ');
    }

    @Override
    public void close() {
        closed = true;
        auto.close();
        if (worldRetry != null) worldRetry.cancel();
        gameCallbacks.forEach(task -> task.completeExceptionally(new IllegalStateException("plugin_closed")));
        synchronized (this) {
            if (prepared != null && !stopping) discard(prepared);
        }
        Request r = active;
        if (r != null) {
            Outcome outcome = stopping ? Outcome.HANDOFF_ACCEPTED : r.submitted ? Outcome.UNCERTAIN : Outcome.CANCELLED;
            operations.complete(r.op.id(), outcome, "plugin_disabled");
            audit.operation(r.op, outcome.name(), "plugin_disabled");
            r.finished.complete(null);
            active = null;
        }
        saves.close();
        if (!stopping) link.leave(false);
        link.close();
        scheduler.shutdownNow();
        configIO.shutdownNow();
        io.shutdown();
        audit.close();
    }
}
