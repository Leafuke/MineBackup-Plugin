package com.leafuke.minebackup.plugin.command;

import com.leafuke.minebackup.plugin.interop.InteropClient;
import com.leafuke.minebackup.plugin.runtime.PluginRuntime;
import net.md_5.bungee.api.ChatColor;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/** Keeps each chat page or confirmation attached to its sender and its original route. */
final class CommandMenus {
    private static final long READ_TIME = Duration.ofSeconds(135).toNanos();
    private static final long CLICK_TIME = Duration.ofSeconds(60).toNanos();
    private static final int MAX_MENUS = 256;
    private final PluginRuntime runtime;
    private final LinkedHashMap<UUID, Menu> menus = new LinkedHashMap<>();

    CommandMenus(PluginRuntime runtime) {
        this.runtime = runtime;
    }

    record Origin(InteropClient client, InteropClient.World world, InteropClient.Binding binding) {
        boolean current(PluginRuntime runtime) {
            return client == runtime.link() && world == client.world() && binding == client.binding();
        }

        boolean bound() {
            return binding != null && binding.id() != null && !binding.choice().target().isBlank();
        }
    }

    static final class Menu {
        final UUID id = UUID.randomUUID();
        final CommandSender sender;
        final Origin origin;
        final CommandAccess access;
        final List<Action> actions = new ArrayList<>();
        long deadline = System.nanoTime() + READ_TIME;

        Menu(CommandSender sender, Origin origin, CommandAccess access) {
            this.sender = sender;
            this.origin = origin;
            this.access = access;
        }
    }

    private record Action(CommandAccess access, Runnable run) {}

    Origin origin() {
        InteropClient client = runtime.link();
        return new Origin(client, client.world(), client.binding());
    }

    Menu open(CommandSender sender, Origin origin, CommandAccess access) {
        long now = System.nanoTime();
        menus.values().removeIf(menu -> menu.sender == sender && menu.access == access || now - menu.deadline >= 0
                || !CommandAccess.isCurrent(menu.sender) || !menu.origin.current(runtime));
        if (menus.size() >= MAX_MENUS) menus.pollFirstEntry();
        Menu menu = new Menu(sender, origin, access);
        menus.put(menu.id, menu);
        return menu;
    }

    boolean live(Menu menu) {
        return menus.get(menu.id) == menu && current(menu);
    }

    private boolean current(Menu menu) {
        return System.nanoTime() - menu.deadline < 0 && CommandAccess.isCurrent(menu.sender)
                && menu.access.allowed(menu.sender) && menu.origin.current(runtime);
    }

    void click(CommandSender sender, UUID id, int index) {
        Menu menu = menus.get(id);
        if (menu == null || menu.sender != sender || !current(menu) || index < 1 || index > menu.actions.size()) {
            runtime.messages().send(sender, "command_menu_expired");
            return;
        }
        Action action = menu.actions.get(index - 1);
        if (!action.access.allowed(sender)) {
            runtime.messages().send(sender, "no_permission");
            return;
        }
        menus.remove(id);
        action.run.run();
    }

    void clear() {
        menus.clear();
    }

    final class Page {
        private final Menu menu;
        private final List<BaseComponent> line = new ArrayList<>();

        Page(Menu menu) {
            this.menu = menu;
            menu.actions.clear();
            menu.deadline = System.nanoTime() + CLICK_TIME;
        }

        Page text(String key, Object... args) {
            return legacy(runtime.messages().text(menu.sender, key, args));
        }

        Page legacy(String value) {
            line.add(TextComponent.fromLegacy(value));
            return this;
        }

        Page literal(String value, String tooltip) {
            TextComponent text = new TextComponent(value);
            if (!tooltip.isEmpty()) text.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new Text(tooltip)));
            line.add(text);
            return this;
        }

        Page action(String labelKey, CommandAccess access, Runnable action) {
            return actionLabel(runtime.messages().text(menu.sender, labelKey), access, action);
        }

        Page actionLabel(String label, CommandAccess access, Runnable action) {
            if (!access.allowed(menu.sender)) return this;
            menu.actions.add(new Action(access, action));
            String command = "/mb _action " + menu.id + " " + menu.actions.size();
            TextComponent control = new TextComponent("[" + label + "]");
            control.setColor(ChatColor.AQUA);
            control.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
            control.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new Text(command)));
            line.add(control);
            if (!(menu.sender instanceof Player)) line.add(new TextComponent(" " + command.substring(1) + " "));
            return this;
        }

        Page send() {
            if (line.isEmpty()) return this;
            BaseComponent[] message = line.toArray(BaseComponent[]::new);
            if (menu.sender instanceof Player player) player.spigot().sendMessage(message);
            else menu.sender.sendMessage(TextComponent.toLegacyText(message));
            line.clear();
            return this;
        }
    }
}
