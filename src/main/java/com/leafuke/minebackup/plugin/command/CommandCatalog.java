package com.leafuke.minebackup.plugin.command;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.leafuke.minebackup.plugin.interop.InteropClient;
import com.leafuke.minebackup.plugin.interop.InteropWire;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static com.leafuke.minebackup.plugin.interop.InteropWire.object;
import static com.leafuke.minebackup.plugin.interop.InteropWire.string;

/** Translates the v3 catalogs into read-only choices and exact operation references. */
final class CommandCatalog {
    private CommandCatalog() {}

    record Named(String ref, String label) {}

    record Backup(String ref, String label, String comment, Instant createdAt, boolean local, boolean ready) {
        boolean usable() { return local && ready; }
    }

    record Backups(UUID active, String activeName, UUID viewed, String viewedName,
                   String revision, boolean divergent, boolean filtered, List<Backup> entries) {
        boolean sameBranchState(Backups current) {
            return filtered == current.filtered && Objects.equals(active, current.active)
                    && Objects.equals(viewed, current.viewed) && revision.equals(current.revision);
        }
    }

    record Branch(UUID id, String name, UUID update, UUID version, String state, String preview) {
        boolean switchable() { return state.equals("ready") || state.equals("prepare_required"); }
    }

    record Branches(String project, String source, UUID active, String activeName, List<Branch> entries) {}

    static CompletableFuture<List<Named>> configs(CommandMenus.Origin origin) {
        return read(origin, "configs", object(), rows -> named(rows, "configRef"));
    }

    static CompletableFuture<List<Named>> targets(CommandMenus.Origin origin, String config) {
        return read(origin, "targets", object("configRef", config), rows -> named(rows, "targetRef"));
    }

    static boolean offers(CommandMenus.Origin origin, String capability) {
        return origin.bound() && origin.binding().choice().capabilities().contains(capability);
    }

    static boolean worldOffers(CommandMenus.Origin origin, String capability) {
        return offers(origin, capability) && origin.binding().choice().scope().equals("world");
    }

    static boolean branchesAvailable(CommandMenus.Origin origin, boolean checkout) {
        return checkout ? worldOffers(origin, "branchCheckout") && worldOffers(origin, "restoreSidecar")
                : worldOffers(origin, "branchBackupCatalog");
    }

    static CompletableFuture<Backups> current(CommandMenus.Origin origin, UUID branch) {
        String target = origin.binding().choice().target();
        if (!offers(origin, "branchBackupCatalog")) return flat(origin, target);
        JsonObject filters = boundFilters(origin.binding());
        if (branch != null) filters.addProperty("branchId", branch.toString());
        return read(origin, "branchBackups", filters, rows -> {
            JsonObject header = rows.get(0).getAsJsonObject();
            UUID active = optionalId(header, "activeBranch");
            UUID viewed = optionalId(header, "branchId");
            if (!Objects.equals(viewed, branch == null ? active : branch)) throw new IOException("wrong_branch");
            return new Backups(active, branchName(header, active, "activeName"), viewed, branchName(header, viewed, "name"),
                    string(header, "revision"), InteropWire.bool(header, "divergent"), true, backupRows(rows, 1));
        });
    }

    static CompletableFuture<Backups> flat(CommandMenus.Origin origin, String target) {
        return read(origin, "backups", object("targetRef", target), rows ->
                new Backups(null, "", null, "", "", false, false, backupRows(rows, 0)));
    }

    static CompletableFuture<Backup> latest(CommandMenus.Origin origin) {
        return read(origin, "latest", object("targetRef", origin.binding().choice().target()), rows ->
                rows.isEmpty() ? null : backup(rows.get(0).getAsJsonObject()));
    }

    static CompletableFuture<Branches> branches(CommandMenus.Origin origin, boolean browseOnly) {
        JsonObject filters = boundFilters(origin.binding());
        filters.addProperty("limit", 12);
        if (browseOnly) filters.addProperty("browseOnly", true);
        return read(origin, "branches", filters, rows -> branchRows(rows, null));
    }

    static CompletableFuture<Branches> preview(CommandMenus.Origin origin, Branch branch) {
        JsonObject filters = boundFilters(origin.binding());
        filters.addProperty("limit", 12);
        filters.addProperty("branchId", branch.id.toString());
        filters.addProperty("updateId", branch.update.toString());
        return read(origin, "branch", filters, rows -> branchRows(rows, branch));
    }

    private static JsonObject boundFilters(InteropClient.Binding binding) {
        return object("targetRef", binding.choice().target(), "sessionId", binding.world().session(),
                "bindingId", binding.id());
    }

    private static List<Named> named(JsonArray rows, String field) throws IOException {
        var result = new ArrayList<Named>();
        var seen = new HashSet<String>();
        for (var entry : rows) {
            JsonObject row = entry.getAsJsonObject();
            String ref = reference(row, field);
            if (seen.add(ref)) result.add(new Named(ref, optional(row, "label", ref)));
        }
        return List.copyOf(result);
    }

    private static List<Backup> backupRows(JsonArray rows, int start) throws IOException {
        var result = new ArrayList<Backup>();
        var seen = new HashSet<String>();
        for (int i = start; i < rows.size(); i++) {
            Backup backup = backup(rows.get(i).getAsJsonObject());
            if (seen.add(backup.ref)) result.add(backup);
            else if (start != 0) throw new IOException("duplicate_backup");
        }
        result.sort(Comparator.comparing(Backup::createdAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return List.copyOf(result);
    }

    private static Backup backup(JsonObject row) throws IOException {
        String ref = reference(row, "backupRef");
        if (ref.contains("/") || ref.contains("\\") || ref.equals(".") || ref.equals(".."))
            throw new IOException("invalid_backup_reference");
        boolean local = !row.has("local") || InteropWire.bool(row, "local");
        boolean ready = row.has("ready") ? InteropWire.bool(row, "ready") : local;
        Instant date;
        try {
            date = Instant.parse(optional(row, "createdAt", ""));
        } catch (DateTimeException unknown) {
            date = null;
        }
        return new Backup(ref, optional(row, "label", ref), optional(row, "comment", ""), date, local, ready);
    }

    private static Branches branchRows(JsonArray rows, Branch requested) throws IOException {
        JsonObject header = rows.get(0).getAsJsonObject();
        var entries = new ArrayList<Branch>();
        var seen = new HashSet<UUID>();
        for (int i = 1; i < rows.size(); i++) {
            JsonObject row = rows.get(i).getAsJsonObject();
            String state = string(row, "state");
            UUID id = InteropWire.uuid(row, "branchId");
            UUID update = optionalId(row, "updateId");
            UUID version = optionalId(row, "versionId");
            if (!seen.add(id)) throw new IOException("duplicate_branch");
            var branch = new Branch(id, string(row, "name"), update, version, state, optional(row, "preview", ""));
            if (branch.switchable() && (update == null || version == null))
                throw new IOException("incomplete_branch");
            if (requested != null && (!requested.id.equals(id) || !requested.update.equals(update)))
                throw new IOException("wrong_branch_tip");
            entries.add(branch);
        }
        if (requested != null && entries.size() != 1) throw new IOException("missing_branch");
        return new Branches(string(header, "project"), string(header, "source"), optionalId(header, "activeBranch"),
                optional(header, "activeName", ""), List.copyOf(entries));
    }

    private static String branchName(JsonObject row, UUID id, String key) throws IOException {
        return id == null ? "" : string(row, key);
    }

    private static UUID optionalId(JsonObject row, String key) throws IOException {
        return row.has(key) && !row.get(key).isJsonNull() ? InteropWire.uuid(row, key) : null;
    }

    private static String optional(JsonObject row, String key, String fallback) {
        var member = row.get(key);
        return member != null && member.isJsonPrimitive() && member.getAsJsonPrimitive().isString()
                ? member.getAsString() : fallback;
    }

    private static String reference(JsonObject row, String key) throws IOException {
        String result = string(row, key);
        if (result.isBlank() || result.length() > 2048 || !result.equals(result.strip())
                || result.codePoints().anyMatch(Character::isISOControl)) throw new IOException("invalid_reference");
        return result;
    }

    private interface Parser<T> {
        T parse(JsonArray rows) throws IOException;
    }

    private static <T> CompletableFuture<T> read(CommandMenus.Origin origin, String view, JsonObject filters, Parser<T> parser) {
        return origin.client().catalog(origin.binding(), view, filters).thenApply(rows -> {
            try {
                return parser.parse(rows);
            } catch (IOException | RuntimeException invalid) {
                throw new CompletionException(invalid);
            }
        });
    }
}
