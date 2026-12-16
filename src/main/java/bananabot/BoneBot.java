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
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BoneBot v2 (Fabric, Minecraft 1.21.11)
 *  K = start / stop        J = dump the open GUI's slots to chat (debug)
 *
 * Loop:
 *  /shop -> Drop -> Bone -> "Buy 36 stacks" (largest pack that fits your free slots)
 *  /order -> click Bone in main menu -> scan ALL pages, remember the highest $ each
 *         -> go back to that page -> click that order -> "Deliver Items" GUI
 *         -> shift-click every bone stack in -> close (-> confirm if asked)
 *  repeat until you press K again.
 */
public class BoneBot implements ClientModInitializer {

    // ====================== CONFIG ======================
    static final String[] SHOP_PATH = {"drop", "bone", "buy more"};
    /** Buy-pack sizes, biggest first. Slot names look like "Buy 36 stacks" / "Buy 1 stack". */
    static final int[] BUY_SIZES = {36, 9, 8, 7, 6, 5, 4, 3, 2, 1};
    static final String NEXT_WORD = "next";
    static final String[] PREV_WORDS = {"previous", "prev"};
    static final String[] CONFIRM_WORDS = {"confirm", "accept"};
    static final int MAX_PAGES = 15;
    static final int CLICK_DELAY = 6;
    static final int PAGE_DELAY = 8;
    static final int COMMAND_DELAY = 20;
    static final int BUY_DELAY = 12;
    static final int NO_ORDER_RETRY = 100;
    static final int DEPOSIT_PER_TICK = 2;
    /** Re-scan all pages for a better order after this many deliveries to the remembered one. */
    static final int RESCAN_EVERY = 10;
    // ====================================================

    static final Pattern PRICE =
            Pattern.compile("\\$\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([kKmMbB])?");
    static final Pattern PAGE = Pattern.compile("\\[\\s*(\\d+)\\s*/\\s*(\\d+)\\s*\\]");

    enum S { OPEN_SHOP, SHOP_NAV, BUY, ORDER }
    enum Phase { MENU, SCAN, GOTO, PICK }

    static KeyBinding toggleKey, dumpKey;
    static boolean running = false;
    static S state = S.OPEN_SHOP;
    static Phase phase = Phase.MENU;

    static int wait, step, fails, cmdTries;
    static int lastEmpty = -1, buyStuck;
    static int curPage = 1, pendingPage = -1, bestPage = -1, gotoPage = 0, menuClicks, lastSig, titleTotal = -1;
    static double bestPrice = -1;
    static int confirmWait, lastBones = -1, depositStuck;
    static boolean usePickup = false;
    // remembered best order (page + slot + price) so we don't re-scan every time
    static int memPage = -1, memSlot = -1, memUses;
    static double memPrice = -1;
    static boolean useMem = false, afterConfirm = false;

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
            memPage = -1; memUses = 0;
            if (running && mc.player != null && emptyInvSlots(mc) == 0 && countBones(mc) > 0)
                resetTo(S.ORDER);              // already carrying a full load: go deliver first
            else
                resetTo(S.OPEN_SHOP);
            msg(mc, running ? "§aON" : "§cOFF");
        }
        while (dumpKey.wasPressed()) dump(mc);

        if (!running || mc.player == null || mc.interactionManager == null) return;
        if (wait > 0) { wait--; return; }

        switch (state) {
            case OPEN_SHOP -> openShop(mc);
            case SHOP_NAV -> shopNav(mc);
            case BUY -> buy(mc);
            case ORDER -> orderTick(mc);
        }
    }

    // ------------------------------------------------------------- SHOP
    void openShop(MinecraftClient mc) {
        if (handler(mc) != null) { resetTo(S.SHOP_NAV); wait = CLICK_DELAY; return; }
        if (++cmdTries > 8) { stop(mc, "/shop never opened a GUI."); return; }
        mc.player.networkHandler.sendChatCommand("shop");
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
        if (++step >= SHOP_PATH.length) { state = S.BUY; fails = 0; lastEmpty = -1; buyStuck = 0; }
    }

    void buy(MinecraftClient mc) {
        int empty = emptyInvSlots(mc);
        if (empty == 0) {
            if (countBones(mc) == 0) { stop(mc, "Inventory is full of non-bone items. Empty it first."); return; }
            mc.player.closeHandledScreen();
            resetTo(S.ORDER);
            wait = CLICK_DELAY;
            return;
        }
        ScreenHandler h = handler(mc);
        if (h == null) { resetTo(S.OPEN_SHOP); return; }

        int size = 1;
        for (int n : BUY_SIZES) if (n <= empty) { size = n; break; }
        Slot s = find(h, "buy " + size + " stack");
        if (s == null) {
            if (++fails > 10) {
                mc.player.closeHandledScreen();
                resetTo(S.OPEN_SHOP);
                wait = COMMAND_DELAY;
            } else wait = 5;
            return;
        }
        fails = 0;
        if (empty == lastEmpty) {
            if (++buyStuck >= 4) { stop(mc, "Buying isn't adding bones (not enough money?)."); return; }
        } else buyStuck = 0;
        lastEmpty = empty;
        click(mc, h, s);
        wait = BUY_DELAY;
    }

    // ------------------------------------------------------------ ORDER
    void orderTick(MinecraftClient mc) {
        ScreenHandler h = handler(mc);
        if (h == null) {
            if (confirmWait > 0) { confirmWait--; wait = 2; return; }
            if (++cmdTries > 12) { stop(mc, "/order never opened a GUI."); return; }
            phase = Phase.MENU;
            mc.player.networkHandler.sendChatCommand("order");
            wait = COMMAND_DELAY;
            return;
        }
        cmdTries = 0;
        String title = mc.currentScreen.getTitle().getString().toLowerCase();

        if (title.contains("confirm")) { confirmTick(mc, h); return; }   // "Confirm Delivery" also contains "deliver": check first
        if (title.contains("deliver")) { depositTick(mc, h); return; }
        confirmWait = 0;

        if (!title.contains("order")) { mc.player.closeHandledScreen(); wait = 5; return; }

        if (countBones(mc) == 0) {                   // out of bones -> restock
            mc.player.closeHandledScreen();
            resetTo(S.OPEN_SHOP);
            wait = COMMAND_DELAY;
            return;
        }

        if (title.contains("main menu")) {
            if (phase != Phase.MENU) {               // clicked bone, waiting for the list to load
                if (++fails > 25) restartOrder(mc); else wait = 3;
                return;
            }
            menuStep(mc, h);
        } else {
            listStep(mc, h, title);
        }
    }

    void menuStep(MinecraftClient mc, ScreenHandler h) {
        fails = 0;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || !s.getStack().isOf(Items.BONE)) continue;
            click(mc, h, s);
            afterConfirm = false;
            if (memPage > 0 && ++memUses > RESCAN_EVERY) { memPage = -1; memUses = 0; }
            useMem = memPage > 0;                    // reuse remembered best order: skip the scan
            if (useMem) gotoPage = memPage;
            phase = gotoPage > 1 ? Phase.GOTO : (useMem ? Phase.PICK : Phase.SCAN);
            curPage = 1; pendingPage = -1; bestPrice = -1; bestPage = -1; lastSig = 0; menuClicks = 0;
            wait = PAGE_DELAY * 2;
            return;
        }
        Slot n = find(h, NEXT_WORD);
        if (n != null && ++menuClicks <= MAX_PAGES) { click(mc, h, n); wait = PAGE_DELAY; return; }
        msg(mc, "No bone in the order menu right now, retrying...");
        menuClicks = 0;
        mc.player.closeHandledScreen();
        wait = NO_ORDER_RETRY;
    }

    void listStep(MinecraftClient mc, ScreenHandler h, String title) {
        if (phase == Phase.MENU) {                   // just clicked an order, waiting for Deliver GUI
            if (afterConfirm) { afterConfirm = false; restartOrder(mc); return; }
            if (++fails > 25) restartOrder(mc); else wait = 3;
            return;
        }
        int tp = pageFromTitle(title);
        if (tp > 0 && pendingPage > 0 && tp != pendingPage) {   // page not loaded yet
            if (++fails > 25) restartOrder(mc); else wait = 3;
            return;
        }
        fails = 0;
        pendingPage = -1;
        if (tp > 0) curPage = tp;

        if (phase == Phase.GOTO) {                   // walking forward to the best page
            if (curPage < gotoPage) {
                Slot n = find(h, NEXT_WORD);
                if (n != null) { click(mc, h, n); curPage++; pendingPage = curPage; wait = PAGE_DELAY; return; }
            }
            bestPage = curPage;
            gotoPage = 0;
            phase = Phase.PICK;
        }

        if (phase == Phase.SCAN) {                   // read every page, remember the best $ each
            int sig = signature(h);
            if (sig == lastSig) {                    // page didn't change: we were already on the last one
                curPage = Math.max(1, curPage - 1);
                phase = Phase.PICK;
            } else {
                lastSig = sig;
                Slot b = bestOnPage(h);
                if (b != null) {
                    double p = price(b.getStack());
                    if (p > bestPrice) { bestPrice = p; bestPage = curPage; }
                }
                Slot next = find(h, NEXT_WORD);
                boolean more = next != null && curPage < MAX_PAGES && (titleTotal <= 0 || curPage < titleTotal);
                if (more) {
                    click(mc, h, next);
                    curPage++;
                    pendingPage = curPage;
                    wait = PAGE_DELAY;
                    return;
                }
                phase = Phase.PICK;
            }
        }

        // PICK with remembered order: same page, same slot, same price -> deliver straight away
        if (useMem) {
            Slot m = memSlotValid(h);
            useMem = false;
            if (m == null) { memPage = -1; gotoPage = 0; restartOrder(mc); return; }   // order gone: full re-scan
            msg(mc, "Delivering to remembered order: $" + String.format("%,.0f", memPrice) + " each");
            click(mc, h, m);
            gotoPage = 0;
            phase = Phase.MENU;
            fails = 0;
            wait = CLICK_DELAY * 2;
            return;
        }

        // PICK: go to the best page, click the best order
        if (bestPage < 0) {
            msg(mc, "No bone orders found, retrying...");
            mc.player.closeHandledScreen();
            phase = Phase.MENU;
            wait = NO_ORDER_RETRY;
            return;
        }
        if (curPage != bestPage) {
            Slot prev = findAny(h, PREV_WORDS);
            if (prev != null) { click(mc, h, prev); curPage--; pendingPage = curPage; wait = PAGE_DELAY; return; }
            gotoPage = bestPage;                     // no "previous" button: reopen and walk forward
            mc.player.closeHandledScreen();
            phase = Phase.MENU;
            wait = COMMAND_DELAY;
            return;
        }
        Slot best = bestOnPage(h);
        if (best == null) { restartOrder(mc); return; }
        msg(mc, "Delivering to order: $" + String.format("%,.0f", price(best.getStack())) + " each");
        memPage = curPage; memSlot = best.id; memPrice = price(best.getStack()); memUses = 0;
        click(mc, h, best);
        gotoPage = 0;
        phase = Phase.MENU;
        fails = 0;
        wait = CLICK_DELAY * 2;
    }

    void confirmTick(MinecraftClient mc, ScreenHandler h) {
        Slot c = find(h, "confirm");
        if (c == null) { if (++fails > 20) restartOrder(mc); else wait = 3; return; }
        fails = 0;
        click(mc, h, c);                             // the green CONFIRM button
        afterConfirm = true;
        confirmWait = 0;
        phase = Phase.MENU;
        gotoPage = 0;
        wait = CLICK_DELAY * 2;
    }

    static Slot memSlotValid(ScreenHandler h) {
        if (memSlot < 0 || memSlot >= h.slots.size()) return null;
        Slot s = h.slots.get(memSlot);
        if (s.inventory instanceof PlayerInventory || s.getStack().isEmpty()) return null;
        double p = price(s.getStack());
        return (p >= 0 && Math.abs(p - memPrice) <= Math.max(1.0, memPrice * 0.001)) ? s : null;
    }

    void depositTick(MinecraftClient mc, ScreenHandler h) {
        fails = 0;
        int before = countBones(mc);
        int moved = 0;
        if (before > 0) {
            for (Slot s : h.slots) {
                if (moved >= DEPOSIT_PER_TICK) break;
                if (!(s.inventory instanceof PlayerInventory) || !s.getStack().isOf(Items.BONE)) continue;
                Slot target = firstEmptyContainer(h);
                if (target == null) break;           // delivery box full
                if (usePickup) {
                    mc.interactionManager.clickSlot(h.syncId, s.id, 0, SlotActionType.PICKUP, mc.player);
                    mc.interactionManager.clickSlot(h.syncId, target.id, 0, SlotActionType.PICKUP, mc.player);
                } else {
                    mc.interactionManager.clickSlot(h.syncId, s.id, 0, SlotActionType.QUICK_MOVE, mc.player);
                }
                moved++;
            }
        }
        if (moved == 0) { finishDeposit(mc); return; }
        if (before == lastBones) {
            if (++depositStuck >= 4) {
                if (!usePickup) { usePickup = true; depositStuck = 0; }   // shift-click blocked: use normal clicks
                else { finishDeposit(mc); return; }
            }
        } else depositStuck = 0;
        lastBones = before;
        wait = 2;
    }

    void finishDeposit(MinecraftClient mc) {
        mc.player.closeHandledScreen();              // closing the Deliver GUI hands the items in
        lastBones = -1;
        depositStuck = 0;
        confirmWait = 30;
        phase = Phase.MENU;
        gotoPage = 0;
        wait = CLICK_DELAY;
    }

    void restartOrder(MinecraftClient mc) {
        mc.player.closeHandledScreen();
        phase = Phase.MENU;
        fails = 0;
        wait = COMMAND_DELAY;
    }

    // ------------------------------------------------------------ helpers
    static void resetTo(S s) {
        state = s; phase = Phase.MENU;
        step = 0; fails = 0; cmdTries = 0; wait = 0;
        lastEmpty = -1; buyStuck = 0; gotoPage = 0; confirmWait = 0; lastBones = -1; depositStuck = 0;
        useMem = false; afterConfirm = false;
    }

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

    static Slot find(ScreenHandler h, String keyword) {
        String k = keyword.toLowerCase();
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory) continue;
            ItemStack st = s.getStack();
            if (!st.isEmpty() && st.getName().getString().toLowerCase().contains(k)) return s;
        }
        return null;
    }

    static Slot findAny(ScreenHandler h, String[] keywords) {
        for (String k : keywords) {
            Slot s = find(h, k);
            if (s != null) return s;
        }
        return null;
    }

    static Slot firstEmptyContainer(ScreenHandler h) {
        for (Slot s : h.slots)
            if (!(s.inventory instanceof PlayerInventory) && s.getStack().isEmpty()) return s;
        return null;
    }

    /** Container slot with the highest parsed price on this page. */
    static Slot bestOnPage(ScreenHandler h) {
        Slot best = null;
        double bp = -1;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || s.getStack().isEmpty()) continue;
            double p = price(s.getStack());
            if (p > bp) { bp = p; best = s; }
        }
        return best;
    }

    static int countBones(MinecraftClient mc) {
        int n = 0;
        for (Slot s : mc.player.currentScreenHandler.slots)
            if (s.inventory instanceof PlayerInventory && s.getIndex() < 36 && s.getStack().isOf(Items.BONE))
                n += s.getStack().getCount();
        return n;
    }

    static int emptyInvSlots(MinecraftClient mc) {
        int n = 0;
        for (Slot s : mc.player.currentScreenHandler.slots)
            if (s.inventory instanceof PlayerInventory && s.getIndex() < 36 && s.getStack().isEmpty()) n++;
        return n;
    }

    static int pageFromTitle(String t) {
        Matcher m = PAGE.matcher(t);
        if (m.find()) { titleTotal = Integer.parseInt(m.group(2)); return Integer.parseInt(m.group(1)); }
        titleTotal = -1;
        return -1;
    }

    static int signature(ScreenHandler h) {
        int x = 17;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory) continue;
            ItemStack st = s.getStack();
            if (st.isEmpty()) continue;
            x = x * 31 + st.getName().getString().hashCode();
            LoreComponent l = st.get(DataComponentTypes.LORE);
            if (l != null) for (Text t : l.lines()) x = x * 31 + t.getString().hashCode();
        }
        return x;
    }

    /** Price from lore. Prefers lines with "each"/"per", then "price", then any $ amount. -1 if none. */
    static double price(ItemStack st) {
        LoreComponent lore = st.get(DataComponentTypes.LORE);
        if (lore == null) return -1;
        double each = -1, pr = -1, any = -1;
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
            String l = line.toLowerCase();
            if (any < 0) any = v;
            if (each < 0 && (l.contains("each") || l.contains("per"))) each = v;
            if (pr < 0 && l.contains("price")) pr = v;
        }
        return each >= 0 ? each : (pr >= 0 ? pr : any);
    }

    static void dump(MinecraftClient mc) {
        if (mc.player == null) return;
        ScreenHandler h = handler(mc);
        if (h == null) { msg(mc, "Open a GUI first, then press J."); return; }
        msg(mc, "Title: " + mc.currentScreen.getTitle().getString());
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || s.getStack().isEmpty()) continue;
            ItemStack st = s.getStack();
            StringBuilder sb = new StringBuilder();
            LoreComponent lore = st.get(DataComponentTypes.LORE);
            if (lore != null) for (Text t : lore.lines()) sb.append(t.getString()).append(" / ");
            double p = price(st);
            msg(mc, "#" + s.id + " " + st.getName().getString() + " | " + sb + (p >= 0 ? "price=" + p : ""));
        }
    }

    static void msg(MinecraftClient mc, String s) {
        if (mc.player != null) mc.player.sendMessage(Text.literal("§e[BoneBot] §r" + s), false);
    }
}
