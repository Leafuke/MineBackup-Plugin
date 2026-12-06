package com.leafuke.minebackup.plugin.message;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.leafuke.minebackup.plugin.config.PluginConfig;
import net.md_5.bungee.api.ChatColor;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class MessageService {
    private static final String FALLBACK_LANGUAGE = "en_us";
    private final JavaPlugin plugin;
    private final Map<String, Map<String, String>> languages = new HashMap<>();
    private volatile PluginConfig.Localization configuration;

    public MessageService(JavaPlugin plugin, PluginConfig.Localization configuration) throws IOException {
        this.plugin = plugin;
        load("en_us");
        load("zh_cn");
        configure(configuration);
    }

    public void configure(PluginConfig.Localization value) {
        configuration = java.util.Objects.requireNonNull(value, "value");
    }

    public void send(CommandSender sender, String key, Object... arguments) {
        sender.sendMessage(text(sender, key, arguments));
    }

    public String linkKey(String code) {
        return hasLinkMessage(code) ? "link." + code : "link.unverified";
    }

    public boolean hasLinkMessage(String code) {
        return languages.get(FALLBACK_LANGUAGE).containsKey("link." + code);
    }

    public void cloudTask(CommandSender sender, String message, UUID domain, UUID operation, boolean canQuery) {
        if (!canQuery) {
            sender.sendMessage(message);
            return;
        }
        String command = "/mb cloud status " + domain + " " + operation;
        if (sender instanceof Player player) {
            player.spigot().sendMessage(TextComponent.fromLegacy(message + "  "),
                    queryButton(text(sender, "minebackup.cloud.status"), command));
        } else {
            sender.sendMessage(message + "  " + command);
        }
    }

    static TextComponent queryButton(String label, String command) {
        TextComponent button = new TextComponent(label);
        button.setColor(ChatColor.AQUA);
        button.setUnderlined(true);
        button.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
        button.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new Text(command)));
        return button;
    }

    public String text(CommandSender sender, String key, Object... arguments) {
        PluginConfig.Localization snapshot = configuration;
        String language = sender instanceof Player player && snapshot.followPlayerLocale()
                ? normalize(player.getLocale())
                : snapshot.defaultLanguage();
        Map<String, String> selected = languages.getOrDefault(language, languages.get(FALLBACK_LANGUAGE));
        String template = selected.getOrDefault(key, languages.get(FALLBACK_LANGUAGE).getOrDefault(key, key));
        try {
            return arguments.length == 0 ? template : String.format(template, arguments);
        } catch (RuntimeException exception) {
            plugin.getLogger().warning("Invalid translation format for " + key);
            return template;
        }
    }

    private void load(String language) throws IOException {
        try (InputStream stream = plugin.getResource("lang/" + language + ".json")) {
            if (stream == null) {
                throw new IOException("Missing language resource: " + language);
            }
            Map<String, String> values = new Gson().fromJson(
                    new InputStreamReader(stream, StandardCharsets.UTF_8),
                    new TypeToken<Map<String, String>>() { }.getType());
            if (values == null) {
                throw new IOException("Empty language resource: " + language);
            }
            languages.put(language, Map.copyOf(values));
        }
    }

    private static String normalize(String locale) {
        String normalized = locale == null ? FALLBACK_LANGUAGE : locale.toLowerCase(Locale.ROOT).replace('-', '_');
        return normalized.startsWith("zh") ? "zh_cn" : "en_us";
    }
}
