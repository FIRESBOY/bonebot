package bananabot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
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

import java.util.ArrayList;
import java.util.List;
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
    static final int MAX_PAGES = 60;
    static final int CLICK_DELAY = 6;
    static final int PAGE_DELAY = 1;
    static final int COMMAND_DELAY = 20;
    static final int BUY_DELAY = 12;
    static final int NO_ORDER_RETRY = 100;
    static final int DEPOSIT_PER_TICK = 2;
    /** Re-scan all pages after this many deliveries (default: never, only when the order is completed). */
    static final int RESCAN_EVERY = 100000;   // effectively: remember the order until it is gone
    // ====================================================

    static final Pattern PRICE =
            Pattern.compile("\\$\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([kKmMbB])?");
    static final Pattern PAGE = Pattern.compile("(\\d+)\\s*/\\s*(\\d+)");

    enum S { OPEN_SHOP, SHOP_NAV, BUY, ORDER }
    enum Phase { MENU, SCAN, GOTO, PICK, WAIT }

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
    static Phase gotoThen = Phase.PICK;
    static String memName = "", bestName = "";
    static int probeStep = 0;
    static int settleSig = 0, settleCount = 0, emptyTicks = 0, goneCount = 0, navWait = 0;
    static String status = "";
    static boolean rescanRequested = false, staleOrder = false;
    static final Pattern ORDER_MSG = Pattern.compile(
            "(\\S+)\\s+has ordered\\s+([0-9][0-9.,]*\\s*[kKmMbB]?)\\s*x\\s+(.+?)\\s+for\\s+\\$\\s*([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([kKmMbB])?\\s+each",
            Pattern.CASE_INSENSITIVE);

    @Override
    public void onInitializeClient() {
        KeyBinding.Category cat = KeyBinding.Category.create(Identifier.of("bonebot", "main"));
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.bonebot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, cat));
        dumpKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.bonebot.dump", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_J, cat));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientReceiveMessageEvents.GAME.register(BoneBot::onGameMessage);
        // HUD layer is hidden by open menus, so: HUD when no menu is open, and draw on top of every menu otherwise
        HudRenderCallback.EVENT.register((ctx, tickCounter) -> {
            if (MinecraftClient.getInstance().currentScreen == null) drawOverlay(ctx);
        });
        ScreenEvents.AFTER_INIT.register((client, screen, sw, sh) ->
                ScreenEvents.afterRender(screen).register((scr, ctx, mx, my, td) -> drawOverlay(ctx)));
    }

    // ---------------------------------------------------------- chat watcher
    /** Watches server chat for new bone orders and for "order cancelled / already processed". */
    static void onGameMessage(Text message, boolean overlay) {
        if (overlay || !running) return;
        String raw = message.getString().replaceAll("§.", "");
        String low = raw.toLowerCase();

        if (low.contains("currently being cancelled") || low.contains("already processed")) {
            staleOrder = true;                       // the order we clicked is gone
            return;
        }
        Matcher m = ORDER_MSG.matcher(raw);
        if (!m.find()) return;
        String item = m.group(3).trim();
        if (!item.equalsIgnoreCase("bone") && !item.equalsIgnoreCase("bones")) return;

        double v = Double.parseDouble(m.group(4).replace(",", ""));
        if (m.group(5) != null) {
            switch (Character.toLowerCase(m.group(5).charAt(0))) {
                case 'k' -> v *= 1e3;
                case 'm' -> v *= 1e6;
                case 'b' -> v *= 1e9;
            }
        }
        boolean higherThanTarget = memPage > 0 && v > memPrice;
        boolean higherThanScan = phase == Phase.SCAN && v > bestPrice;
        if (higherThanTarget || higherThanScan) {
            rescanRequested = true;
            MinecraftClient mc = MinecraftClient.getInstance();
            msg(mc, "Higher bone order: " + m.group(1) + " $" + String.format("%,.0f", v)
                    + " each (current $" + String.format("%,.0f", Math.max(memPage > 0 ? memPrice : 0, bestPrice)) + ") - will switch");
        }
    }

    // watermark + target + status panel (top-left, dark background, drawn above any menu)
    static void drawOverlay(DrawContext ctx) {
        if (!running) return;
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.textRenderer == null) return;
        TextRenderer tr = mc.textRenderer;
        int maxW = Math.max(110, (mc.getWindow().getScaledWidth() - 176) / 2 - 12);

        List<String> lines = new ArrayList<>();
        List<Integer> colors = new ArrayList<>();
        wrap(tr, "BoneBot by Silent", maxW, 0xFFFFD84D, lines, colors);
        if (memPage > 0 && memPrice > 0)
            wrap(tr, "Target: " + memName + " $" + String.format("%,.0f", memPrice) + " each (page " + memPage + ")",
                    maxW, 0xFF7CFF8A, lines, colors);
        if (!status.isEmpty())
            wrap(tr, status.replaceAll("§.", ""), maxW, 0xFFFFFFFF, lines, colors);

        int width = 0;
        for (String l : lines) width = Math.max(width, tr.getWidth(l));
        ctx.fill(2, 2, 2 + width + 8, 2 + lines.size() * 10 + 6, 0xC0000000);
        int y = 5;
        for (int i = 0; i < lines.size(); i++) {
            ctx.drawTextWithShadow(tr, Text.literal(lines.get(i)), 6, y, colors.get(i));
            y += 10;
        }
    }

    static void wrap(TextRenderer tr, String text, int maxW, int color, List<String> out, List<Integer> cols) {
        StringBuilder cur = new StringBuilder();
        for (String word : text.split(" ")) {
            String test = cur.length() == 0 ? word : cur + " " + word;
            if (cur.length() > 0 && tr.getWidth(test) > maxW) {
                out.add(cur.toString()); cols.add(color);
                cur = new StringBuilder(word);
            } else cur = new StringBuilder(test);
        }
        if (cur.length() > 0) { out.add(cur.toString()); cols.add(color); }
    }

    // ------------------------------------------------------------------ tick
    void tick(MinecraftClient mc) {
        while (toggleKey.wasPressed()) {
            running = !running;
            memPage = -1; memUses = 0; rescanRequested = false; staleOrder = false;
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
        setStatus("Opening /shop");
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
        setStatus("Buying bones: " + size + " stack(s), " + empty + " free slots");
        click(mc, h, s);
        wait = BUY_DELAY;
    }

    // ------------------------------------------------------------ ORDER
    // /order opens ONE big list of every player's order (many pages). Each bone icon is an order,
    // its lore holds "Price: $200 each". We read every page, remember the best, walk back to it.
    void orderTick(MinecraftClient mc) {
        ScreenHandler h = handler(mc);
        if (h == null) {
            if (confirmWait > 0) { confirmWait--; wait = 2; return; }
            if (++cmdTries > 12) { stop(mc, "/order never opened a GUI."); return; }
            phase = Phase.MENU;
            curPage = 1; pendingPage = -1;
            if (rescanRequested) { rescanRequested = false; memPage = -1; }   // fresh /order already has the new order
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
        listStep(mc, h, title);
    }

    void listStep(MinecraftClient mc, ScreenHandler h, String title) {
        if (afterConfirm) { afterConfirm = false; phase = Phase.MENU; }

        if (phase == Phase.WAIT) {                   // clicked an order, waiting for the Deliver GUI
            if (staleOrder) {                        // "order cancelled / already processed"
                staleOrder = false;
                memPage = -1;
                msg(mc, "That order is gone, searching again...");
                restartOrder(mc);
                return;
            }
            if (++fails > 25) { memPage = -1; restartOrder(mc); } else wait = 3;
            return;
        }

        if (rescanRequested) {                       // a higher bone order was posted: reopen /order (fresh list) and re-scan
            rescanRequested = false;
            memPage = -1; useMem = false;
            msg(mc, "Searching again for the highest order...");
            restartOrder(mc);
            return;
        }

        int tp = pageFromTitle(title);               // "[3/18]" in the title
        if (tp > 0 && pendingPage > 0 && tp != pendingPage) {   // page not loaded yet
            if (++fails > 100) restartOrder(mc); else wait = 1;
            return;
        }
        fails = 0;
        pendingPage = -1;
        if (tp > 0) curPage = tp;
        boolean travelling = (phase == Phase.GOTO && curPage != gotoPage);   // just walking: only need the buttons
        if (!travelling && !settled(h)) return;      // reading/clicking an order: page must be completely loaded

        // ---- MENU: fresh list, decide the plan
        if (phase == Phase.MENU) {
            bestPrice = -1; bestPage = -1; lastSig = 0;
            if (memPage > 0 && ++memUses > RESCAN_EVERY) { memPage = -1; memUses = 0; }
            if (memPage > 0) {                       // remembered order: go straight to its page
                useMem = true;
                probeStep = 0;
                gotoPage = memPage; gotoThen = Phase.PICK; phase = Phase.GOTO;
            } else {
                useMem = false;
                if (curPage > 1) { gotoPage = 1; gotoThen = Phase.SCAN; phase = Phase.GOTO; }
                else phase = Phase.SCAN;
            }
        }

        // ---- SCAN: read every page with NEXT PAGE, remember the highest $ each
        if (phase == Phase.SCAN) {
            int sig = signature(h);
            boolean same = (tp <= 0 && sig == lastSig);   // without page numbers: same page twice = end
            if (same) curPage = Math.max(1, curPage - 1);
            else {
                lastSig = sig;
                Slot b = bestBoneOnPage(h);
                if (b != null) {
                    double p = price(b.getStack());
                    if (p > bestPrice) { bestPrice = p; bestPage = curPage; bestName = b.getStack().getName().getString(); }
                }
                setStatus("Scanning page " + curPage + (titleTotal > 0 ? "/" + titleTotal : "") + "  |  best so far: "
                        + (bestPrice > 0 ? "$" + String.format("%,.0f", bestPrice) + " each (page " + bestPage + ")" : "none yet"));
                Slot next = find(h, NEXT_WORD);
                boolean more = next != null && curPage < MAX_PAGES && (titleTotal <= 0 || curPage < titleTotal);
                if (more) { click(mc, h, next); curPage++; pendingPage = curPage; wait = PAGE_DELAY; return; }
            }
            if (bestPage < 0) {
                msg(mc, "No bone orders found, retrying...");
                mc.player.closeHandledScreen();
                phase = Phase.MENU;
                wait = NO_ORDER_RETRY;
                return;
            }
            msg(mc, "Best bone order: $" + String.format("%,.0f", bestPrice) + " each (page " + bestPage + ")");
            memPage = bestPage; memPrice = bestPrice; memName = bestName; memSlot = -1; memUses = 0;
            useMem = true; probeStep = 0;
            gotoPage = bestPage; gotoThen = Phase.PICK; phase = Phase.GOTO;
        }

        // ---- GOTO: walk to gotoPage (forward with NEXT, back with PREVIOUS)
        if (phase == Phase.GOTO) {
            if (curPage < gotoPage) {
                Slot n = find(h, NEXT_WORD);
                if (n != null) { click(mc, h, n); curPage++; pendingPage = curPage; wait = PAGE_DELAY; return; }
                if (++navWait <= 40) { wait = 1; return; }           // button not loaded yet
                gotoPage = curPage;
            } else if (curPage > gotoPage) {
                Slot pv = findAny(h, PREV_WORDS);
                if (pv != null) { click(mc, h, pv); curPage--; pendingPage = curPage; wait = PAGE_DELAY; return; }
                if (++navWait <= 40) { wait = 1; return; }           // button not loaded yet
                // no previous button: reopen /order (page 1) and walk forward to the remembered page
                mc.player.closeHandledScreen();
                phase = Phase.MENU;
                wait = COMMAND_DELAY;
                return;
            }
            phase = gotoThen;
        }

        // ---- PICK: find the remembered order (by owner name + price), click it
        if (phase == Phase.PICK) {
            Slot target = findBoneByPrice(h, memPrice, memName, memSlot);
            if (target == null) {
                // the list shifts as players place orders: look on the neighbouring pages too
                int[] offs = {1, -1, 2, -2, 3, -3};
                while (probeStep < offs.length) {
                    int np = memPage + offs[probeStep++];
                    if (np < 1 || (titleTotal > 0 && np > titleTotal) || np == curPage) continue;
                    gotoPage = np; gotoThen = Phase.PICK; phase = Phase.GOTO;
                    return;
                }
                if (++goneCount >= 3) { stop(mc, "Couldn't find the best order 3 times in a row. Press J on /order and send me the chat."); return; }
                msg(mc, "Order is gone, searching again...");   // completed by someone / by us
                memPage = -1; useMem = false;
                restartOrder(mc);
                return;
            }
            useMem = false;
            goneCount = 0;
            memPage = curPage; memSlot = target.id; memPrice = price(target.getStack());
            memName = target.getStack().getName().getString();
            msg(mc, "Delivering to " + memName + ": $" + String.format("%,.0f", memPrice) + " each (page " + curPage + ")");
            staleOrder = false;
            click(mc, h, target);
            phase = Phase.WAIT;
            gotoPage = 0;
            fails = 0;
            wait = CLICK_DELAY * 2;
        }
    }

    /** Bone order (container slot) with the highest price on this page. */
    static Slot bestBoneOnPage(ScreenHandler h) {
        Slot best = null;
        double bp = -1;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || !s.getStack().isOf(Items.BONE)) continue;
            double p = price(s.getStack());
            if (p > bp) { bp = p; best = s; }
        }
        return best;
    }

    /** Bone order on this page with (almost) exactly this price. Prefers same owner name, then same slot. */
    static Slot findBoneByPrice(ScreenHandler h, double pr, String name, int prefer) {
        Slot byName = null, bySlot = null, any = null;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || !s.getStack().isOf(Items.BONE)) continue;
            double p = price(s.getStack());
            if (p < 0 || Math.abs(p - pr) > Math.max(0.5, pr * 0.0005)) continue;
            if (byName == null && name != null && name.equals(s.getStack().getName().getString())) byName = s;
            if (bySlot == null && s.id == prefer) bySlot = s;
            if (any == null) any = s;
        }
        return byName != null ? byName : (bySlot != null ? bySlot : any);
    }

    void confirmTick(MinecraftClient mc, ScreenHandler h) {
        Slot c = find(h, "confirm");
        if (c == null) { if (++fails > 20) restartOrder(mc); else wait = 3; return; }
        fails = 0;
        setStatus("Confirming delivery");
        click(mc, h, c);                             // the green CONFIRM button
        afterConfirm = true;
        confirmWait = 0;
        phase = Phase.MENU;
        gotoPage = 0;
        wait = CLICK_DELAY * 2;
    }

    void depositTick(MinecraftClient mc, ScreenHandler h) {
        fails = 0;
        int before = countBones(mc);
        setStatus("Putting bones into the order (" + before + " left)");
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
        curPage = 1; pendingPage = -1;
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
        settleSig = 0; settleCount = 0; emptyTicks = 0; navWait = 0;   // next screen must finish loading before we read it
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

    /**
     * True once the GUI has finished filling (the server sends items/buttons a moment after opening).
     * Fast path: a completely full order page (all 45 order slots + Next button) cannot receive anything
     * more, so it is accepted immediately. Pages that are not full (last page etc.) must stay unchanged
     * for several consecutive ticks first.
     */
    static boolean settled(ScreenHandler h) {
        int filled = 0, top = 0;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || s.getStack().isEmpty()) continue;
            filled++;
            if (s.id < 45) top++;
        }
        if (filled == 0 && ++emptyTicks <= 60) { wait = 1; return false; }
        boolean navReady = find(h, NEXT_WORD) != null || (titleTotal > 0 && curPage >= titleTotal);
        if (top >= 45 && navReady && titleTotal > 0) return true;
        int sig = signature(h);
        if (sig != settleSig) { settleSig = sig; settleCount = 0; wait = 1; return false; }
        if (++settleCount < 4) { wait = 1; return false; }
        return true;
    }

    static void setStatus(String t) { status = t; }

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
        if (h == null) { chat(mc, "Open a GUI first, then press J."); return; }
        chat(mc, "Title: " + mc.currentScreen.getTitle().getString());
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || s.getStack().isEmpty()) continue;
            ItemStack st = s.getStack();
            StringBuilder sb = new StringBuilder();
            LoreComponent lore = st.get(DataComponentTypes.LORE);
            if (lore != null) for (Text t : lore.lines()) sb.append(t.getString()).append(" / ");
            double p = price(st);
            chat(mc, "#" + s.id + " " + st.getName().getString() + " | " + sb + (p >= 0 ? "price=" + p : ""));
        }
    }

    /** Chat only (debug dump). */
    static void chat(MinecraftClient mc, String s) {
        if (mc.player != null) mc.player.sendMessage(Text.literal("§e[BoneBot] §r" + s), false);
    }

    /** Chat + on-screen status. */
    static void msg(MinecraftClient mc, String s) {
        status = s;
        chat(mc, s);
    }
}
