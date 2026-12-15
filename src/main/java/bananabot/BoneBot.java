package bananabot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BoneBot (Fabric, Minecraft 1.21.11)
 *  K = start / stop the loop
 *  J = dump the slots of the open GUI to chat (use it to tune the keywords below)
 *
 * Loop: /shop -> drop -> bone -> buy until inventory full
 *       -> /order -> deliver to highest-paying bone order until out of bones
 *       -> repeat (re-scans the board every click, so a finished order is skipped automatically)
 */
public class BoneBot implements ClientModInitializer {

    // ====================== CONFIG (edit, then rebuild) ======================
    /** Slot-name keywords clicked in order inside /shop (case-insensitive, "contains"). */
    static final String[] SHOP_PATH = {"drop", "bone"};
    /** Clicks on the bone purchase screen. Trailing "?" = optional (skipped if not found).
     *  The LAST entry is clicked repeatedly until the inventory is full. */
    static final String[] BUY_PATH = {"stack?", "buy"};
    /** Keyword of the "next page" button in /order. */
    static final String NEXT_PAGE = "next";
    static final int MAX_PAGES = 3;
    /** Ticks between actions (20 ticks = 1 second). Don't go too low. */
    static final int CLICK_DELAY = 6;
    static final int COMMAND_DELAY = 20;
    /** Ticks to wait before re-checking when no bone order exists. */
    static final int NO_ORDER_RETRY = 100;
    // =========================================================================

    static final Pattern PRICE =
            Pattern.compile("\\$\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([kKmMbB])?");

    enum S { OPEN_SHOP, SHOP_NAV, BUY, OPEN_ORDER, DELIVER }

    static KeyBinding toggleKey, dumpKey;
    static boolean running = false;
    static S state = S.OPEN_SHOP;
    static int wait = 0, step = 0, bstep = 0, fails = 0, pages = 0, cmdTries = 0;

    @Override
    public void onInitializeClient() {
        KeyBinding.Category cat = KeyBinding.Category.create(Identifier.of("bonebot", "main"));
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.bonebot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, cat));
        dumpKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.bonebot.dump", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_J, cat));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    // ------------------------------------------------------------------ tick
    void tick(MinecraftClient mc) {
        while (toggleKey.wasPressed()) {
            running = !running;
            resetTo(S.OPEN_SHOP);
            msg(mc, running ? "§aON" : "§cOFF");
        }
        while (dumpKey.wasPressed()) dump(mc);

        if (!running || mc.player == null || mc.interactionManager == null) return;
        if (wait > 0) { wait--; return; }

        switch (state) {
            case OPEN_SHOP -> openGui(mc, "shop", S.SHOP_NAV);
            case SHOP_NAV -> shopNav(mc);
            case BUY -> buy(mc);
            case OPEN_ORDER -> openGui(mc, "order", S.DELIVER);
            case DELIVER -> deliver(mc);
        }
    }

    // ------------------------------------------------------------- states
    void openGui(MinecraftClient mc, String cmd, S next) {
        if (handler(mc) != null) {          // a GUI is open
            cmdTries = 0;
            resetTo(next);
            wait = CLICK_DELAY;
            return;
        }
        if (++cmdTries > 8) { stop(mc, "/" + cmd + " never opened a GUI."); return; }
        mc.player.networkHandler.sendChatCommand(cmd);
        wait = COMMAND_DELAY;
    }

    void shopNav(MinecraftClient mc) {
        ScreenHandler h = handler(mc);
        if (h == null) { resetTo(S.OPEN_SHOP); return; }
        Slot s = find(h, SHOP_PATH[step]);
        if (s == null) {
            if (++fails > 20) stop(mc, "Can't find '" + SHOP_PATH[step] + "' in shop. Press J to inspect.");
            wait = 5;
            return;
        }
        click(mc, h, s);
        fails = 0;
        wait = CLICK_DELAY;
        if (++step >= SHOP_PATH.length) { state = S.BUY; bstep = 0; }
    }

    void buy(MinecraftClient mc) {
        if (inventoryFull(mc)) {
            mc.player.closeHandledScreen();
            resetTo(S.OPEN_ORDER);
            wait = CLICK_DELAY;
            return;
        }
        ScreenHandler h = handler(mc);
        if (h == null) { resetTo(S.OPEN_SHOP); return; }

        String kw = BUY_PATH[bstep];
        boolean optional = kw.endsWith("?");
        if (optional) kw = kw.substring(0, kw.length() - 1);

        Slot s = find(h, kw);
        if (s == null) {
            if (optional) { bstep++; return; }
            if (++fails > 10) {               // purchase screen probably reset: restart from /shop
                fails = 0;
                mc.player.closeHandledScreen();
                resetTo(S.OPEN_SHOP);
                wait = COMMAND_DELAY;
            } else wait = 5;
            return;
        }
        fails = 0;
        click(mc, h, s);
        wait = CLICK_DELAY;
        if (bstep < BUY_PATH.length - 1) bstep++;   // last step stays => repeated buying
    }

    void deliver(MinecraftClient mc) {
        ScreenHandler h = handler(mc);
        if (h == null) { resetTo(S.OPEN_ORDER); return; }

        if (countBones(mc) == 0) {                  // out of bones -> restock
            mc.player.closeHandledScreen();
            resetTo(S.OPEN_SHOP);
            wait = COMMAND_DELAY;
            return;
        }

        // make sure we're holding bones in hotbar slot 1
        PlayerInventory inv = mc.player.getInventory();
        if (inv.getSelectedSlot() != 0) {
            inv.setSelectedSlot(0);
            mc.player.networkHandler.sendPacket(new UpdateSelectedSlotC2SPacket(0));
        }
        Slot hot0 = playerSlot(h, 0);
        if (hot0 != null && !hot0.getStack().isOf(Items.BONE)) {
            for (Slot s : h.slots) {
                if (s.inventory instanceof PlayerInventory && s.getStack().isOf(Items.BONE)) {
                    mc.interactionManager.clickSlot(h.syncId, s.id, 0, SlotActionType.SWAP, mc.player);
                    wait = CLICK_DELAY;
                    return;
                }
            }
        }

        // find the highest-paying bone order on this page
        Slot best = null;
        double bestPrice = -1;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory) continue;
            ItemStack st = s.getStack();
            if (st.isEmpty() || !isBone(st)) continue;
            double p = price(st);
            if (p > bestPrice) { bestPrice = p; best = s; }
        }

        if (best == null) {
            Slot next = find(h, NEXT_PAGE);
            if (next != null && pages < MAX_PAGES) {
                pages++;
                click(mc, h, next);
                wait = CLICK_DELAY * 2;
            } else {                                 // no bone orders: close, wait, look again
                pages = 0;
                mc.player.closeHandledScreen();
                resetTo(S.OPEN_ORDER);
                wait = NO_ORDER_RETRY;
            }
            return;
        }
        click(mc, h, best);                          // holding bones + click = deliver
        wait = CLICK_DELAY;
    }

    // ------------------------------------------------------------ helpers
    static void resetTo(S s) { state = s; step = 0; bstep = 0; fails = 0; pages = 0; cmdTries = 0; wait = 0; }

    static void stop(MinecraftClient mc, String why) {
        running = false;
        msg(mc, "§cStopped: " + why);
    }

    static ScreenHandler handler(MinecraftClient mc) {
        if (mc.currentScreen == null) return null;
        ScreenHandler h = mc.player.currentScreenHandler;
        return h == mc.player.playerScreenHandler ? null : h;
    }

    static void click(MinecraftClient mc, ScreenHandler h, Slot s) {
        mc.interactionManager.clickSlot(h.syncId, s.id, 0, SlotActionType.PICKUP, mc.player);
    }

    /** First non-empty GUI (non-player-inventory) slot whose name contains the keyword. */
    static Slot find(ScreenHandler h, String keyword) {
        String k = keyword.toLowerCase();
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory) continue;
            ItemStack st = s.getStack();
            if (!st.isEmpty() && st.getName().getString().toLowerCase().contains(k)) return s;
        }
        return null;
    }

    static Slot playerSlot(ScreenHandler h, int index) {
        for (Slot s : h.slots)
            if (s.inventory instanceof PlayerInventory && s.getIndex() == index) return s;
        return null;
    }

    static boolean isBone(ItemStack st) {
        return st.isOf(Items.BONE)
                || st.getName().getString().toLowerCase().matches(".*\\bbones?\\b(?! meal).*");
    }

    static int countBones(MinecraftClient mc) {
        int n = 0;
        for (Slot s : mc.player.currentScreenHandler.slots)
            if (s.inventory instanceof PlayerInventory && s.getStack().isOf(Items.BONE)) n += s.getStack().getCount();
        return n;
    }

    static boolean inventoryFull(MinecraftClient mc) {
        for (Slot s : mc.player.currentScreenHandler.slots)
            if (s.inventory instanceof PlayerInventory && s.getIndex() < 36 && s.getStack().isEmpty()) return false;
        return true;
    }

    /** Reads the order's price from its lore. Prefers lines saying each/per/price. */
    static double price(ItemStack st) {
        LoreComponent lore = st.get(DataComponentTypes.LORE);
        if (lore == null) return -1;
        double any = -1, hinted = -1;
        for (Text t : lore.lines()) {
            String line = t.getString();
            Matcher m = PRICE.matcher(line);
            if (!m.find()) continue;
            double v = Double.parseDouble(m.group(1).replace(",", ""));
            if (m.group(2) != null) {
                switch (Character.toLowerCase(m.group(2).charAt(0))) {
                    case 'k' -> v *= 1e3;
                    case 'm' -> v *= 1e6;
                    case 'b' -> v *= 1e9;
                }
            }
            if (any < 0) any = v;
            String l = line.toLowerCase();
            if (hinted < 0 && (l.contains("each") || l.contains("per") || l.contains("price"))) hinted = v;
        }
        return hinted >= 0 ? hinted : any;
    }

    static void dump(MinecraftClient mc) {
        if (mc.player == null) return;
        ScreenHandler h = handler(mc);
        if (h == null) { msg(mc, "Open a GUI first, then press J."); return; }
        msg(mc, "Title: " + mc.currentScreen.getTitle().getString());
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || s.getStack().isEmpty()) continue;
            ItemStack st = s.getStack();
            LoreComponent lore = st.get(DataComponentTypes.LORE);
            String l0 = (lore != null && !lore.lines().isEmpty()) ? lore.lines().get(0).getString() : "";
            msg(mc, "#" + s.id + " " + st.getName().getString() + " | " + l0
                    + (isBone(st) ? " | price=" + price(st) : ""));
        }
    }

    static void msg(MinecraftClient mc, String s) {
        if (mc.player != null) mc.player.sendMessage(Text.literal("§e[BoneBot] §r" + s), false);
    }
}
