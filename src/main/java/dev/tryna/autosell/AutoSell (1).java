package dev.tryna.autosell;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.dialog.DialogScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.lwjgl.glfw.GLFW;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class AutoSell implements ClientModInitializer {
    private static final int MAX_MISSES = 5;

    private boolean running;
    private boolean waitingForMenu;
    private boolean keyWasDown;
    private String command;
    private long nextAction;
    private long timeout;
    private long menuSeen;
    private int misses;
    private boolean full;
    private long lastSend;
    private int fullWait = 15000; // backup retry if no "bought" message is seen

    // Timings in milliseconds
    private int interval = 2000;
    private int clickDelay = 400;

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
            literal("autosell")
                .then(literal("start").executes(c -> { start(Minecraft.getInstance()); return 1; }))
                .then(literal("stop").executes(c -> { stop(Minecraft.getInstance(), "stopped"); return 1; }))
                .then(literal("interval").then(argument("ms", IntegerArgumentType.integer(500, 600000)).executes(c -> {
                    interval = IntegerArgumentType.getInteger(c, "ms");
                    say(Minecraft.getInstance(), "interval = " + interval + " ms");
                    return 1;
                })))
                .then(literal("fullwait").then(argument("ms", IntegerArgumentType.integer(5000, 600000)).executes(c -> {
                    fullWait = IntegerArgumentType.getInteger(c, "ms");
                    say(Minecraft.getInstance(), "full wait = " + fullWait + " ms");
                    return 1;
                })))
                .then(literal("clickdelay").then(argument("ms", IntegerArgumentType.integer(100, 10000)).executes(c -> {
                    clickDelay = IntegerArgumentType.getInteger(c, "ms");
                    say(Minecraft.getInstance(), "click delay = " + clickDelay + " ms");
                    return 1;
                })))
        ));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        // Watches chat and the text above the hotbar
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> onMessage(message.getString()));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> running = false);
    }

    private void start(Minecraft client) {
        // Same as pressing up arrow: take the newest command you typed
        command = null;
        var history = client.gui.getChat().getRecentChat().descendingIterator();
        while (history.hasNext()) {
            String line = history.next();
            if (line.startsWith("/") && !line.startsWith("/autosell")) {
                command = line.substring(1);
                break;
            }
        }
        if (command == null) {
            say(client, "type your sell command once first, then start");
            return;
        }
        running = true;
        waitingForMenu = false;
        misses = 0;
        full = false;
        nextAction = System.currentTimeMillis() + 1000;
        say(client, "repeating /" + command + " (F8 to stop)");
    }

    private void stop(Minecraft client, String why) {
        running = false;
        say(client, why);
    }

    private void onMessage(String raw) {
        if (!running) return;
        String text = plain(raw);
        long now = System.currentTimeMillis();
        boolean limit = text.contains("too many")
            || ((text.contains("max") || text.contains("limit") || text.contains("full"))
                && (text.contains("auction") || text.contains("listing") || text.contains("item")));
        // Only trust a "full" message that arrives right after we tried to sell
        if (limit && now - lastSend < 5000) {
            if (!full) say(Minecraft.getInstance(), "listings full, waiting for a sale");
            full = true;
            waitingForMenu = false;
            misses = 0;
            nextAction = now + fullWait;
        } else if (full && (text.contains("bought your") || text.contains("purchased your"))) {
            full = false;
            nextAction = now + 1000;
        }
    }

    private void say(Minecraft client, String text) {
        if (client.player != null) {
            client.player.displayClientMessage(Component.literal("[AutoSell] " + text), false);
        }
    }

    private void tick(Minecraft client) {
        boolean keyDown = InputConstants.isKeyDown(client.getWindow(), GLFW.GLFW_KEY_F8);
        boolean pressed = keyDown && !keyWasDown;
        keyWasDown = keyDown;

        if (client.player == null || client.gameMode == null) return;
        if (pressed) {
            if (running) stop(client, "stopped");
            else start(client);
        }
        if (!running) return;

        long now = System.currentTimeMillis();
        if (!waitingForMenu) {
            // Don't send while you have a screen open, or with an empty hand for /ah sell
            if (now < nextAction || client.screen != null) return;
            if (command.startsWith("ah sell") && client.player.getMainHandItem().isEmpty()) return;
            client.player.connection.sendCommand(command);
            lastSend = now;
            waitingForMenu = true;
            menuSeen = 0;
            timeout = now + 5000;
            return;
        }

        // The "Are you sure?" popup with No / Yes buttons
        if (client.screen instanceof DialogScreen<?> dialog) {
            if (menuSeen == 0) menuSeen = now;
            if (now - menuSeen < clickDelay) return;
            AbstractButton yes = findYes(dialog);
            if (yes != null && yes.keyPressed(new KeyEvent(GLFW.GLFW_KEY_ENTER, 0, 0))) {
                waitingForMenu = false;
                misses = 0;
                nextAction = now + interval;
                return;
            }
        }

        if (client.screen instanceof AbstractContainerScreen<?> screen) {
            if (menuSeen == 0) menuSeen = now;
            if (now - menuSeen < clickDelay) return;
            AbstractContainerMenu menu = screen.getMenu();
            for (Slot slot : menu.slots) {
                if (slot.container != client.player.getInventory() && isConfirm(slot.getItem())) {
                    client.gameMode.handleInventoryMouseClick(menu.containerId, slot.index, 0, ClickType.PICKUP, client.player);
                    waitingForMenu = false;
                    misses = 0;
                    nextAction = now + interval;
                    return;
                }
            }
        }

        if (now > timeout) {
            if (misses == 0) report(client);
            waitingForMenu = false;
            nextAction = now + interval;
            if (++misses >= MAX_MISSES) stop(client, "stopped: no confirm button found 5 times in a row");
        }
    }

    // Looks through the popup, including nested panels, for the Yes button
    private AbstractButton findYes(ContainerEventHandler parent) {
        for (GuiEventListener child : parent.children()) {
            if (child instanceof AbstractButton button) {
                String label = plain(button.getMessage().getString()).trim();
                if (label.equals("yes") || label.equals("confirm")) return button;
            }
            if (child instanceof ContainerEventHandler inner) {
                AbstractButton found = findYes(inner);
                if (found != null) return found;
            }
        }
        return null;
    }

    private boolean isConfirm(ItemStack item) {
        if (item.isEmpty()) return false;
        String name = plain(item.getHoverName().getString());
        if (name.contains("cancel") || name.contains("decline")) return false;
        return item.is(Items.LIME_STAINED_GLASS_PANE) || item.is(Items.GREEN_STAINED_GLASS_PANE)
            || name.contains("confirm") || name.contains("accept") || name.contains("yes");
    }

    // Turns small caps lettering into normal lowercase letters
    private String plain(String text) {
        String small = "\u1d00\u0299\u1d04\u1d05\u1d07\ua730\u0262\u029c\u026a\u1d0a\u1d0b\u029f\u1d0d\u0274\u1d0f\u1d18\u01eb\u0280\ua731\u1d1b\u1d1c\u1d20\u1d21x\u028f\u1d22";
        StringBuilder out = new StringBuilder();
        for (char c : text.toCharArray()) {
            int i = small.indexOf(c);
            out.append(i >= 0 ? (char) ('a' + i) : Character.toLowerCase(c));
        }
        return out.toString();
    }

    // Says what was on screen when no confirm button was found
    private void report(Minecraft client) {
        if (!(client.screen instanceof AbstractContainerScreen<?> screen)) {
            say(client, client.screen == null ? "debug: no menu opened" : "debug: popup is not a chest-style menu: " + screenTitle(client));
            return;
        }
        say(client, "debug: menu \"" + screenTitle(client) + "\"");
        for (Slot slot : screen.getMenu().slots) {
            if (slot.container != client.player.getInventory() && !slot.getItem().isEmpty()) {
                say(client, slot.index + ": " + slot.getItem().getItem() + " \"" + slot.getItem().getHoverName().getString() + "\"");
            }
        }
    }

    private String screenTitle(Minecraft client) {
        return client.screen.getTitle().getString();
    }
}
