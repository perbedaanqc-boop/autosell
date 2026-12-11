package dev.tryna.autosell;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;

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
                .then(literal("clickdelay").then(argument("ms", IntegerArgumentType.integer(100, 10000)).executes(c -> {
                    clickDelay = IntegerArgumentType.getInteger(c, "ms");
                    say(Minecraft.getInstance(), "click delay = " + clickDelay + " ms");
                    return 1;
                })))
        ));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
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
        nextAction = System.currentTimeMillis() + 1000;
        say(client, "repeating /" + command + " (F8 to stop)");
    }

    private void stop(Minecraft client, String why) {
        running = false;
        say(client, why);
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
            waitingForMenu = true;
            menuSeen = 0;
            timeout = now + 5000;
            return;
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
            waitingForMenu = false;
            nextAction = now + interval;
            if (++misses >= MAX_MISSES) stop(client, "stopped: no confirm button found 5 times in a row");
        }
    }

    private boolean isConfirm(ItemStack item) {
        if (item.isEmpty()) return false;
        String name = item.getHoverName().getString().toLowerCase(Locale.ROOT);
        return item.is(Items.LIME_STAINED_GLASS_PANE) || name.contains("confirm") || name.equals("yes");
    }
}
