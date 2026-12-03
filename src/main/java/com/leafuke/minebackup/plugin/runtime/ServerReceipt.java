package com.leafuke.minebackup.plugin.runtime;

import com.google.gson.JsonObject;
import com.leafuke.minebackup.plugin.interop.InteropSnapshot;
import com.leafuke.minebackup.plugin.message.MessageService;
import org.bukkit.command.CommandSender;

import java.io.IOException;
import java.util.Objects;
import java.util.Set;

import static com.leafuke.minebackup.plugin.interop.InteropWire.integer;
import static com.leafuke.minebackup.plugin.interop.InteropWire.string;
import static com.leafuke.minebackup.plugin.runtime.OperationCoordinator.Outcome;

/** Validate the operation-specific result before rendering it or releasing its local owner. */
record ServerReceipt(Outcome outcome, String detail, JsonObject cloud) {
    private static final Set<String> PUBLICATIONS = Set.of("uploaded", "published", "absent", "partial", "disabled", "unconfirmed");

    static ServerReceipt read(InteropSnapshot snapshot, JsonObject options) throws IOException {
        JsonObject result = snapshot.result();
        String outcome = string(result, "outcome");
        boolean success = outcome.equals("succeeded");
        String detail = result.has("code") ? string(result, "code") : "";
        if (snapshot.kind().equals("cloudUpload") && (success || result.has("archive"))) {
            checkRef(result, options);
            for (String field : new String[]{"archive", "metadata", "index"})
                if (!PUBLICATIONS.contains(string(result, field))) throw new IOException("invalid_publication");
        }
        if (snapshot.kind().equals("cloudHistoryPull") && (success || result.has("unit"))) {
            if (!Set.of("records", "packs").contains(string(result, "unit"))) throw new IOException("invalid_history_unit");
            integer(result, "imported", 0, Integer.MAX_VALUE);
            integer(result, "conflicts", 0, Integer.MAX_VALUE);
            for (String key : new String[]{"duplicates", "unmatched"})
                if (result.has(key)) integer(result, key, 0, Integer.MAX_VALUE);
        }
        boolean cloud = snapshot.kind().equals("cloudUpload") || snapshot.kind().equals("cloudHistoryPull");
        Outcome state = switch (outcome) {
            case "succeeded" -> Outcome.SUCCESS;
            case "cancelled" -> Outcome.CANCELLED;
            case "failed" -> Outcome.FAILED;
            default -> throw new IOException("invalid_outcome");
        };
        if (InteropSnapshot.changesWorld(snapshot.kind()) && (snapshot.recoveryPending()
                || "unknown".equals(snapshot.disk()) || Set.of("unconfirmed", "abandoned", "openFailed")
                        .contains(Objects.toString(snapshot.followUp(), "")))) {
            state = Outcome.UNCERTAIN;
            detail = "result_unknown";
        } else if (success && snapshot.kind().equals("restore")) {
            detail = checkRef(result, options);
            if (!"committed".equals(snapshot.disk())) throw new IOException("unconfirmed_disk");
        } else if (success && snapshot.kind().equals("backup")) {
            switch (string(result, "effect")) {
                case "unchanged" -> state = Outcome.NO_CHANGES;
                case "copied" -> state = Outcome.COPIED;
                case "created", "reused" -> detail = string(result, "backupRef");
                default -> throw new IOException("invalid_backup_effect");
            }
        }
        return new ServerReceipt(state, detail, cloud ? result : null);
    }

    private static String checkRef(JsonObject result, JsonObject requested) throws IOException {
        String ref = string(result, "backupRef");
        if (requested.has("backupRef") && !ref.equals(string(requested, "backupRef")))
            throw new IOException("wrong_backup");
        return ref;
    }

    void describe(MessageService messages, CommandSender sender) throws IOException {
        if (cloud == null) return;
        if (cloud.has("archive")) {
            messages.send(sender, "minebackup.cloud.files", string(cloud, "backupRef"), publication(messages, sender, "archive"),
                    publication(messages, sender, "metadata"), publication(messages, sender, "index"));
        }
        if (cloud.has("unit")) {
            messages.send(sender, "minebackup.cloud.counts", cloud.get("imported").getAsInt(),
                    messages.text(sender, "minebackup.cloud.unit." + string(cloud, "unit")), cloud.get("conflicts").getAsInt());
            for (String key : new String[]{"duplicates", "unmatched"})
                if (cloud.has(key)) messages.send(sender, "minebackup.cloud." + key, cloud.get(key).getAsInt());
        }
        if (cloud.has("code")) messages.send(sender, "request_failed", string(cloud, "code"));
    }

    private String publication(MessageService messages, CommandSender sender, String field) throws IOException {
        return messages.text(sender, "minebackup.cloud.publication." + string(cloud, field));
    }
}

