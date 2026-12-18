package bananabot;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.loader.api.FabricLoader;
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
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BoneBot by Silent  (Fabric, Minecraft 1.21.11)
 *
 *  K = start / stop        J = dump the open GUI's slots to chat (debug)
 *  /bonebot ...            in-game settings (saved to config/bonebot.properties)
 *
 * Loop:
 *  /shop -> Drop -> Bone -> Buy More -> "Buy 36 stacks" (largest pack that fits your free slots)
 *  /order -> read every page, find the highest-paying bone order, remember it
 *         -> click it -> "Deliver Items": shift-click all bones in -> close -> CONFIRM
 *  repeat. The remembered order is reused until it is gone; a higher new bone order (seen in chat)
 *  makes the bot switch to it.
 *
 * Safety / profit features:
 *  - learns the buy cost per bone from the shop and only sells to orders that pay at least
 *    cost + minProfit, and have at least minQty bones remaining
 *  - on-screen panel (above every menu) with live status, target order, delivered bones and estimated earnings
 *  - watchdog (restarts the cycle if nothing happens for 60 s), stops on death / disconnect
 *  - sound alert when the bot stops itself, ping on every delivery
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
    static final int CLICK_DELAY = 3;
    static final int PAGE_DELAY = 1;
    static final int COMMAND_DELAY = 20;
    static final int BUY_DELAY = 12;
    static final int NO_ORDER_RETRY = 100;
    static final int DEPOSIT_PER_TICK = 6;
    /** Wait this long (ticks) before looking again when no profitable order exists. A new matching order in chat wakes it up instantly. */
    static final int IDLE_RETRY = 300;
    /** If nothing happens for this many ticks (20 = 1 s) the cycle is restarted. */
    static final int WATCHDOG_TICKS = 1200;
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

    // ---- settings (saved in config/bonebot.properties, change in game with /bonebot ...)
    static double cfgMinProfit = 5, cfgMinPrice = 0;
    static int cfgMinQty = 64;
    static boolean cfgSound = true, cfgPanel = true, cfgCompact = false;
    static double costPerBone = 25;              // learned from the shop on the first purchase

    // ---- session stats
    static boolean idleNoOrders = false;
    static long sessionStart = 0;
    static double earned = 0, spent = 0, acctPrice = 0;
    static long delivered = 0, bought = 0;
    static int deliveries = 0, buyStartBones = 0, depositStartBones = -1, acctStart = 0, acctWait = 0;
    static int idleTicks = 0, watchdogHits = 0;
    static boolean acct = false;
    static boolean cmdSent = false, postConfirm = false;
    // shop navigation: verify each click really changed the menu
    static boolean navPending = false;
    static int navSync = -1, navSig = 0, navTicks = 0, navRestarts = 0, dwellSync = -1;
    static long tickCount = 0, dwellStart = 0;
    // confirm screen: verify the click worked; page flips: re-click if ignored
    static boolean confirmPending = false;
    static int confirmSync = -1, confirmTicks = 0, confirmClicks = 0, lastNavKind = 1;
    static long lastNavTick = 0;
    static int cmdPoll = 0, buyPoll = 0;

    // ---- neumorphic dark palette (ARGB)
    static final int BASE = 0xF0262A31, TILE = 0xFF2B3038, WELL = 0xFF1D2025, WELL_EDGE = 0xFF101216;
    static final int TXT = 0xFFE6E9EF, MUTED = 0xFF8E96A3, ACCENT = 0xFF8AB4FF,
            OK = 0xFF6EE7A8, WARN = 0xFFFBD38D, BAD = 0xFFFF8A8A;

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
        loadConfig();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> registerCommands(dispatcher));
        ClientPlayConnectionEvents.DISCONNECT.register((h, c) -> running = false);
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

        double v = amount(m.group(4), m.group(5));
        double qty = amountOf(m.group(2));
        if (v < minPrice() || qty < cfgMinQty) return;       // below our minimum sell price / too small to bother

        MinecraftClient mc = MinecraftClient.getInstance();
        if (idleNoOrders) {                                  // we were waiting for a profitable order: look right now
            idleNoOrders = false;
            wait = 0;
            msg(mc, "New bone order: " + m.group(1) + " " + money(v) + " each - checking now");
            return;
        }
        boolean higherThanTarget = memPage > 0 && v > memPrice;
        boolean higherThanScan = phase == Phase.SCAN && v > bestPrice;
        if (higherThanTarget || higherThanScan) {
            rescanRequested = true;
            msg(mc, "Higher bone order: " + m.group(1) + " " + money(v) + " each (current "
                    + money(Math.max(memPage > 0 ? memPrice : 0, bestPrice)) + ") - will switch");
        }
    }

    // ---------------------------------------------------------- on-screen panel
    // ---- neumorphism helpers: soft raised cards and pressed-in wells, rounded corners
    /** Filled rounded rectangle (corner pixels cut along a circle). */
    static void rrect(DrawContext c, int x, int y, int w, int h, int r, int color) {
        if (w <= 0 || h <= 0) return;
        r = Math.min(r, Math.min(w, h) / 2);
        if (r <= 0) { c.fill(x, y, x + w, y + h, color); return; }
        c.fill(x, y + r, x + w, y + h - r, color);
        for (int i = 0; i < r; i++) {
            double d = r - i - 0.5;
            int off = (int) Math.round(r - Math.sqrt(Math.max(0, (double) r * r - d * d)));
            c.fill(x + off, y + i, x + w - off, y + i + 1, color);
            c.fill(x + off, y + h - 1 - i, x + w - off, y + h - i, color);
        }
    }

    /** Raised ("extruded") surface: dark soft shadow bottom-right, light soft shadow top-left. */
    static void raised(DrawContext c, int x, int y, int w, int h, int r, int base, int depth) {
        rrect(c, x + depth, y + depth, w, h, r, 0x30000000);
        rrect(c, x + depth - 1, y + depth - 1, w, h, r, 0x38000000);
        rrect(c, x - (depth - 1), y - (depth - 1), w, h, r, 0x22FFFFFF);
        rrect(c, x, y, w, h, r, base);
    }

    /** Pressed-in ("inset") well: dark edge top-left, light edge bottom-right. */
    static void inset(DrawContext c, int x, int y, int w, int h, int r) {
        rrect(c, x + 1, y + 1, w, h, r, 0x2EFFFFFF);
        rrect(c, x, y, w, h, r, WELL_EDGE);
        rrect(c, x + 1, y + 1, w - 1, h - 1, Math.max(0, r - 1), WELL);
    }

    static void label(DrawContext c, TextRenderer tr, String t, int x, int y, int color) {
        c.drawText(tr, Text.literal(t), x, y, color, false);
    }

    /** Compact neumorphic panel (top-left, drawn above every menu). */
    static void drawOverlay(DrawContext ctx) {
        if (!running || !cfgPanel) return;
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.textRenderer == null) return;
        TextRenderer tr = mc.textRenderer;
        int sw = mc.getWindow().getScaledWidth();

        Text title = Text.literal("BoneBot").formatted(Formatting.BOLD);
        String by = "by Silent";
        int pad = 6, chipW = 13;
        int titleW = tr.getWidth(title) + 4 + tr.getWidth(by);
        int W = Math.max(128, Math.max(titleW + chipW + pad * 2 + 6, Math.min(146, (sw - 176) / 2 - 12)));   // never cut the name
        int x = 6, y = 6, inner = W - pad * 2;

        List<String> st = new ArrayList<>();
        wrap(tr, status.isEmpty() ? "Starting..." : status.replaceAll("§.", ""), inner - 10, TXT, st, new ArrayList<>());
        while (st.size() > 2) st.remove(st.size() - 1);
        double prog = (state == S.ORDER && phase == Phase.SCAN && titleTotal > 0)
                ? Math.min(1.0, (double) curPage / titleTotal) : -1;
        boolean hasTarget = memPage > 0 && memPrice > 0;

        long el = System.currentTimeMillis() - sessionStart;
        String[][] tiles = cfgCompact ? new String[0][] : new String[][]{
                {"DELIVERED", String.format("%,d", delivered)},
                {"NET", money(earned - spent)},
                {"PER HOUR", el > 60000 ? money(earned * 3600000.0 / el) : "--"},
                {"TIME", clock(el)}};

        int hdrH = 12, tileH = 22, gap = 5;
        int wellH = 7 + st.size() * 9 + (prog >= 0 ? 8 : 0);
        int rowsN = (tiles.length + 1) / 2;
        int H = pad + hdrH + gap + wellH
                + (hasTarget ? gap + 14 : 0)
                + (rowsN > 0 ? gap + rowsN * tileH + (rowsN - 1) * 4 : 0) + pad;

        raised(ctx, x, y, W, H, 6, BASE, 3);                                  // panel surface
        int cy = y + pad;

        // header: full title + status dot
        ctx.drawText(tr, title, x + pad, cy + 2, TXT, false);
        label(ctx, tr, by, x + pad + tr.getWidth(title) + 4, cy + 2, MUTED);
        int cc = idleNoOrders ? WARN : OK;
        int cx = x + W - pad - chipW;
        inset(ctx, cx, cy, chipW, hdrH, 5);
        rrect(ctx, cx + 4, cy + 4, 5, 4, 2, cc);                               // status dot (green = active, yellow = waiting)
        cy += hdrH + gap;

        // status well (+ scan progress)
        inset(ctx, x + pad, cy, inner, wellH, 5);
        int ty = cy + 4;
        for (String l : st) { label(ctx, tr, l, x + pad + 5, ty, TXT); ty += 9; }
        if (prog >= 0) {
            int bx = x + pad + 5, bw = inner - 10;
            inset(ctx, bx, ty + 1, bw, 4, 2);
            int fw = (int) ((bw - 2) * prog);
            if (fw > 1) rrect(ctx, bx + 1, ty + 2, fw, 2, 1, ACCENT);
        }
        cy += wellH;

        // target order: owner on the left, price + page on the right
        if (hasTarget) {
            cy += gap;
            raised(ctx, x + pad, cy, inner, 14, 5, TILE, 2);
            String nm = memName.replace("'s Order", "").replace("'s order", "");
            String right = money(memPrice) + " p" + memPage;
            int rw = tr.getWidth(right);
            label(ctx, tr, tr.trimToWidth(nm, inner - 12 - rw - 6), x + pad + 6, cy + 3, OK);
            label(ctx, tr, right, x + pad + inner - 6 - rw, cy + 3, ACCENT);
            cy += 14;
        }

        // stat tiles (2 x 2)
        if (rowsN > 0) {
            cy += gap;
            int tw = (inner - 5) / 2;
            for (int i = 0; i < tiles.length; i++) {
                int tx = x + pad + (i % 2) * (tw + 5);
                int tyy = cy + (i / 2) * (tileH + 4);
                raised(ctx, tx, tyy, tw, tileH, 5, TILE, 2);
                label(ctx, tr, tiles[i][0], tx + 6, tyy + 4, MUTED);
                int vc = TXT;
                if (tiles[i][0].equals("NET")) vc = earned - spent >= 0 ? OK : BAD;
                else if (tiles[i][0].equals("PER HOUR")) vc = ACCENT;
                label(ctx, tr, tr.trimToWidth(tiles[i][1], tw - 12), tx + 6, tyy + 13, vc);
            }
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
        tickCount++;
        while (toggleKey.wasPressed()) {
            running = !running;
            memPage = -1; memUses = 0; rescanRequested = false; staleOrder = false;
            if (running) { resetStats(); navRestarts = 0; confirmClicks = 0; }
            if (running && mc.player != null && emptyInvSlots(mc) == 0 && countBones(mc) > 0)
                resetTo(S.ORDER);              // already carrying a full load: go deliver first
            else
                resetTo(S.OPEN_SHOP);
            if (running) msg(mc, "§aON §7| sell >= " + money(minPrice()) + " each, qty >= " + cfgMinQty);
            else msg(mc, "§cOFF §7| " + summary());
        }
        while (dumpKey.wasPressed()) dump(mc);

        if (!running || mc.player == null || mc.interactionManager == null) return;
        if (mc.player.getHealth() <= 0f) { stop(mc, "You died."); return; }
        if (acct && --acctWait <= 0) finishAccounting(mc);
        if (idleNoOrders) idleTicks = 0;                              // waiting for an order is not "stuck"
        if (++idleTicks > WATCHDOG_TICKS) { watchdog(mc); return; }
        if (wait > 0) { wait--; return; }

        if (state != S.ORDER && handler(mc) != null && mc.currentScreen != null
                && mc.currentScreen.getTitle().getString().toLowerCase().contains("deliver")) {
            state = S.ORDER; phase = Phase.MENU;      // "Deliver Items" / "Confirm Delivery" must be finished, never navigated as a shop
            navPending = false; cmdSent = false;
        }

        switch (state) {
            case OPEN_SHOP -> openShop(mc);
            case SHOP_NAV -> shopNav(mc);
            case BUY -> buy(mc);
            case ORDER -> orderTick(mc);
        }
    }

    // ------------------------------------------------------------- SHOP
    void openShop(MinecraftClient mc) {
        if (handler(mc) != null) { cmdSent = false; resetTo(S.SHOP_NAV); wait = 2; return; }
        if (cmdSent && ++cmdPoll < 40) { wait = 1; return; }           // command sent: wait for the menu tick by tick
        if (++cmdTries > 8) { stop(mc, "/shop never opened a GUI."); return; }
        setStatus("Opening /shop");
        idleTicks = 0;
        mc.player.networkHandler.sendChatCommand("shop");
        cmdSent = true; cmdPoll = 0;
        wait = 1;
    }

    void shopNav(MinecraftClient mc) {
        ScreenHandler h = handler(mc);
        if (h == null) { resetTo(S.OPEN_SHOP); return; }

        if (navPending) {                            // we clicked: wait for the menu to react
            boolean changed = h.syncId != navSync || signature(h) != navSig;
            if (!changed) {
                if (++navTicks < 10) { wait = 1; return; }
                step = Math.max(0, step - 1);        // same menu after 1 s: the click was ignored, redo it
            }
            navPending = false;
            if (changed && step >= SHOP_PATH.length) {   // last click worked: the buy screen is open
                if (acct) finishAccounting(mc);      // settle the last delivery before new bones arrive
                state = S.BUY; fails = 0; lastEmpty = -1; buyStuck = 0; buyPoll = 0; navRestarts = 0;
                buyStartBones = countBones(mc);
                return;
            }
        }
        if (!dwelled(h, 6)) { wait = 1; return; }    // let a freshly opened menu settle before clicking

        Slot s = find(h, SHOP_PATH[step]);
        if (s == null) {
            if (++fails > 60) { navFailed(mc); return; }
            wait = 2;
            return;
        }
        fails = 0;
        navSync = h.syncId; navSig = signature(h); navTicks = 0; navPending = true;
        setStatus("Shop: " + SHOP_PATH[step]);
        click(mc, h, s);
        step++;
        wait = 2;
    }

    void navFailed(MinecraftClient mc) {
        if (++navRestarts > 3) {
            dump(mc, 14);
            stop(mc, "Can't find '" + SHOP_PATH[Math.min(step, SHOP_PATH.length - 1)] + "' in the shop (menu items listed above).");
            return;
        }
        msg(mc, "Shop menu didn't respond, retrying (" + navRestarts + "/3)");
        mc.player.closeHandledScreen();
        resetTo(S.OPEN_SHOP);
        wait = 3;
    }

    /** True once the current menu (by window id) has been open for at least {@code ticks} ticks. */
    static boolean dwelled(ScreenHandler h, int ticks) {
        if (h.syncId != dwellSync) { dwellSync = h.syncId; dwellStart = tickCount; }
        return tickCount - dwellStart >= ticks;
    }

    void buy(MinecraftClient mc) {
        int empty = emptyInvSlots(mc);
        if (empty == 0) {
            if (countBones(mc) == 0) { stop(mc, "Inventory is full of non-bone items. Empty it first."); return; }
            settleBuy(mc);
            mc.player.closeHandledScreen();
            resetTo(S.ORDER);
            wait = 1;
            return;
        }
        ScreenHandler h = handler(mc);
        if (h == null) { resetTo(S.OPEN_SHOP); return; }

        int size = 1;
        for (int n : BUY_SIZES) if (n <= empty) { size = n; break; }
        Slot s = find(h, "buy " + size + " stack");
        if (s == null) {
            if (++fails > 25) {
                settleBuy(mc);
                mc.player.closeHandledScreen();
                resetTo(S.OPEN_SHOP);
                wait = 3;
            } else wait = 2;
            return;
        }
        fails = 0;
        if (!dwelled(h, 6)) { wait = 1; return; }                    // let the buy screen settle before clicking
        double pack = price(s.getStack());                           // "Price: $57,600" -> cost per bone
        if (pack > 0) {
            double c = pack / (size * 64.0);
            if (Math.abs(c - costPerBone) > 0.01) { costPerBone = c; saveConfig(); }
        }
        if (empty == lastEmpty && buyPoll > 0) { buyPoll--; wait = 1; return; }   // purchase not registered yet: keep checking
        if (empty == lastEmpty) {
            if (++buyStuck >= 4) { stop(mc, "Buying isn't adding bones (not enough money?)."); return; }
        } else buyStuck = 0;
        lastEmpty = empty;
        setStatus("Buying bones: " + size + " stack(s), " + empty + " free slots");
        click(mc, h, s);
        buyPoll = 14;
        wait = 1;
    }

    // ------------------------------------------------------------ ORDER
    // /order opens ONE big list of every player's order (many pages). Each bone icon is an order,
    // its lore holds "Price: $200 each". We read every page, remember the best, walk back to it.
    void orderTick(MinecraftClient mc) {
        if (postConfirm) {                           // just confirmed a delivery
            ScreenHandler ph = handler(mc);
            String pt = (ph == null || mc.currentScreen == null) ? "" : mc.currentScreen.getTitle().getString().toLowerCase();
            if (!pt.contains("deliver") && !pt.contains("confirm")) {   // delivery screens are gone (never close them ourselves: that cancels)
                postConfirm = false;
                if (countBones(mc) == 0) {           // everything delivered: straight to the shop, no extra /order
                    if (ph != null) mc.player.closeHandledScreen();
                    resetTo(S.OPEN_SHOP);
                    return;
                }
            }
        }
        ScreenHandler h = handler(mc);
        if (h == null) {
            if (confirmWait > 0) { confirmWait--; wait = 1; return; }
            if (cmdSent && ++cmdPoll < 40) { wait = 1; return; }       // command sent: wait for the menu tick by tick
            if (++cmdTries > 12) { stop(mc, "/order never opened a GUI."); return; }
            phase = Phase.MENU;
            curPage = 1; pendingPage = -1;
            idleTicks = 0;
            if (rescanRequested) { rescanRequested = false; memPage = -1; }   // fresh /order already has the new order
            mc.player.networkHandler.sendChatCommand("order");
            cmdSent = true; cmdPoll = 0;
            wait = 1;
            return;
        }
        cmdTries = 0; cmdSent = false;
        String title = mc.currentScreen.getTitle().getString().toLowerCase();

        if (title.contains("confirm")) { confirmTick(mc, h); return; }   // "Confirm Delivery" also contains "deliver": check first
        if (title.contains("deliver")) { depositTick(mc, h); return; }
        confirmWait = 0;

        if (!title.contains("order")) { mc.player.closeHandledScreen(); wait = 5; return; }

        if (countBones(mc) == 0) {                   // out of bones -> restock
            mc.player.closeHandledScreen();
            resetTo(S.OPEN_SHOP);
            wait = 3;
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
            int f = ++fails;
            if (f == 14 || f == 40) {                // still no Deliver screen: the click was probably ignored, click the order again
                Slot again = findBoneByPrice(h, memPrice, memName, memSlot);
                if (again != null) click(mc, h, again);
            }
            if (f > 75) { memPage = -1; restartOrder(mc); } else wait = 1;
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
            if (tickCount - lastNavTick >= 20) {     // no change after 1 s: the flip was ignored, click again
                Slot b = lastNavKind > 0 ? find(h, NEXT_WORD) : findAny(h, PREV_WORDS);
                if (b != null) { click(mc, h, b); lastNavTick = tickCount; }
            }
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
            idleNoOrders = false;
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
                if (more) { click(mc, h, next); lastNavKind = 1; lastNavTick = tickCount; curPage++; pendingPage = curPage; wait = PAGE_DELAY; return; }
            }
            if (bestPage < 0) {
                msg(mc, "No profitable bone order (sell >= " + money(minPrice()) + " each, qty >= " + cfgMinQty + "). Waiting...");
                idleNoOrders = true;
                mc.player.closeHandledScreen();
                phase = Phase.MENU;
                curPage = 1; pendingPage = -1;
                wait = IDLE_RETRY;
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
                if (n != null) { click(mc, h, n); lastNavKind = 1; lastNavTick = tickCount; curPage++; pendingPage = curPage; wait = PAGE_DELAY; return; }
                if (++navWait <= 40) { wait = 1; return; }           // button not loaded yet
                gotoPage = curPage;
            } else if (curPage > gotoPage) {
                Slot pv = findAny(h, PREV_WORDS);
                if (pv != null) { click(mc, h, pv); lastNavKind = -1; lastNavTick = tickCount; curPage--; pendingPage = curPage; wait = PAGE_DELAY; return; }
                if (++navWait <= 40) { wait = 1; return; }           // button not loaded yet
                // no previous button: reopen /order (page 1) and walk forward to the remembered page
                mc.player.closeHandledScreen();
                phase = Phase.MENU;
                wait = 3;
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
            depositStartBones = -1;
            click(mc, h, target);
            phase = Phase.WAIT;
            gotoPage = 0;
            fails = 0;
            wait = 2;
        }
    }

    /** Bone order (container slot) with the highest price on this page. */
    static Slot bestBoneOnPage(ScreenHandler h) {
        Slot best = null;
        double bp = -1;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || !s.getStack().isOf(Items.BONE)) continue;
            double p = eligiblePrice(s.getStack());
            if (p > bp) { bp = p; best = s; }
        }
        return best;
    }

    /** Bone order on this page with (almost) exactly this price. Prefers same owner name, then same slot. */
    static Slot findBoneByPrice(ScreenHandler h, double pr, String name, int prefer) {
        Slot byName = null, bySlot = null, any = null;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || !s.getStack().isOf(Items.BONE)) continue;
            double p = eligiblePrice(s.getStack());
            if (p < 0 || Math.abs(p - pr) > Math.max(0.5, pr * 0.0005)) continue;
            if (byName == null && name != null && name.equals(s.getStack().getName().getString())) byName = s;
            if (bySlot == null && s.id == prefer) bySlot = s;
            if (any == null) any = s;
        }
        return byName != null ? byName : (bySlot != null ? bySlot : any);
    }

    void confirmTick(MinecraftClient mc, ScreenHandler h) {
        if (!dwelled(h, 6)) { wait = 1; return; }                       // the server ignores clicks right after a menu opens
        if (confirmPending && h.syncId == confirmSync && ++confirmTicks < 6) {   // we clicked this very menu: give the server time
            wait = 1;
            return;
        }
        Slot c = find(h, "confirm");
        if (c == null) { if (++fails > 60) restartOrder(mc); else wait = 1; return; }
        if (++confirmClicks > 8) {
            dump(mc, 14);
            stop(mc, "Confirm Delivery isn't being accepted (menu items listed above).");
            return;
        }
        fails = 0;
        setStatus(confirmClicks > 1 ? "Confirming delivery (try " + confirmClicks + ")" : "Confirming delivery");
        if (depositStartBones >= 0) { acct = true; acctWait = 25; acctPrice = memPrice; acctStart = depositStartBones; }
        depositStartBones = -1;
        confirmPending = true; confirmSync = h.syncId; confirmTicks = 0;
        click(mc, h, c);                             // the green CONFIRM button
        afterConfirm = true;
        postConfirm = true;                          // once the delivery screens are gone: bones left? no -> shop immediately
        confirmWait = 0;
        phase = Phase.MENU;
        gotoPage = 0;
        wait = 6;
    }

    void depositTick(MinecraftClient mc, ScreenHandler h) {
        if (!dwelled(h, 4)) { wait = 1; return; }                       // let the Deliver menu open fully before clicking
        fails = 0;
        int before = countBones(mc);
        if (depositStartBones < 0) depositStartBones = before;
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
        wait = 1;
    }

    void finishDeposit(MinecraftClient mc) {
        mc.player.closeHandledScreen();              // closing the Deliver GUI hands the items in
        lastBones = -1;
        depositStuck = 0;
        confirmWait = 40;
        phase = Phase.MENU;
        gotoPage = 0;
        wait = 1;
    }

    void restartOrder(MinecraftClient mc) {
        mc.player.closeHandledScreen();
        phase = Phase.MENU;
        curPage = 1; pendingPage = -1;
        fails = 0;
        wait = 3;
    }

    // ------------------------------------------------------------ helpers
    static void resetTo(S s) {
        state = s; phase = Phase.MENU;
        step = 0; fails = 0; cmdTries = 0; wait = 0;
        lastEmpty = -1; buyStuck = 0; gotoPage = 0; confirmWait = 0; lastBones = -1; depositStuck = 0;
        useMem = false; afterConfirm = false;
        idleTicks = 0; depositStartBones = -1;
        cmdSent = false; cmdPoll = 0; postConfirm = false; buyPoll = 0; navPending = false; navTicks = 0;
        confirmPending = false; confirmTicks = 0;
    }

    static void stop(MinecraftClient mc, String why) {
        running = false;
        msg(mc, "§cStopped: " + why + " §7(" + summary() + ")");
        ping(mc, false);
    }

    static ScreenHandler handler(MinecraftClient mc) {
        if (mc.currentScreen == null) return null;
        ScreenHandler h = mc.player.currentScreenHandler;
        return h == mc.player.playerScreenHandler ? null : h;
    }

    static void click(MinecraftClient mc, ScreenHandler h, Slot s) {
        settleSig = 0; settleCount = 0; emptyTicks = 0; navWait = 0;   // next screen must finish loading before we read it
        idleTicks = 0;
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

    // ------------------------------------------------------------ profit rules
    /** Lowest price per bone we are willing to sell at (cost learned from the shop + minimum profit). */
    static double minPrice() { return Math.max(cfgMinPrice, costPerBone + cfgMinProfit); }

    static final Pattern PROGRESS = Pattern.compile(
            "([0-9][0-9.,]*)\\s*([kKmMbB])?\\s*/\\s*([0-9][0-9.,]*)\\s*([kKmMbB])?");

    /** Bones still needed by an order ("Delivered: 6.21K/50K"). Huge value if the line is missing. */
    static double remaining(ItemStack st) {
        LoreComponent lore = st.get(DataComponentTypes.LORE);
        if (lore == null) return Double.MAX_VALUE;
        for (Text t : lore.lines()) {
            String l = t.getString();
            if (!l.toLowerCase().contains("delivered")) continue;
            Matcher m = PROGRESS.matcher(l);
            if (m.find()) return Math.max(0, amount(m.group(3), m.group(4)) - amount(m.group(1), m.group(2)));
        }
        return Double.MAX_VALUE;
    }

    /** Order price per bone, or -1 if the order is not worth delivering to (too cheap / too few bones left). */
    static double eligiblePrice(ItemStack st) {
        double p = price(st);
        if (p < 0 || p < minPrice()) return -1;
        if (remaining(st) < cfgMinQty) return -1;
        return p;
    }

    static double amount(String num, String suffix) {
        double v;
        try { v = Double.parseDouble(num.replace(",", "")); } catch (NumberFormatException e) { return 0; }
        if (suffix != null && !suffix.isEmpty()) {
            switch (Character.toLowerCase(suffix.charAt(0))) {
                case 'k' -> v *= 1e3;
                case 'm' -> v *= 1e6;
                case 'b' -> v *= 1e9;
            }
        }
        return v;
    }

    static double amountOf(String s) {
        Matcher m = Pattern.compile("([0-9][0-9.,]*)\\s*([kKmMbB])?").matcher(s);
        return m.find() ? amount(m.group(1), m.group(2)) : 0;
    }

    // ------------------------------------------------------------ stats
    static void resetStats() {
        sessionStart = System.currentTimeMillis();
        earned = 0; spent = 0; delivered = 0; bought = 0; deliveries = 0;
        acct = false; depositStartBones = -1; idleNoOrders = false; idleTicks = 0; watchdogHits = 0;
    }

    static String summary() {
        return "delivered " + String.format("%,d", delivered) + " bones, est. earned " + money(earned)
                + ", net " + money(earned - spent) + ", " + clock(System.currentTimeMillis() - sessionStart);
    }

    /** Bones bought since the shop was entered -> cost. */
    static void settleBuy(MinecraftClient mc) {
        int now = countBones(mc);
        int gained = now - buyStartBones;
        if (gained > 0) { spent += gained * costPerBone; bought += gained; }
        buyStartBones = now;
    }

    /** Runs 25 ticks after CONFIRM: bones that left the inventory = bones delivered. */
    static void finishAccounting(MinecraftClient mc) {
        if (handler(mc) != null && mc.currentScreen != null) {
            String t = mc.currentScreen.getTitle().getString().toLowerCase();
            if (t.contains("deliver") || t.contains("confirm")) { acctWait = 10; return; }   // not settled yet
        }
        acct = false;
        int d = acctStart - countBones(mc);
        if (d <= 0) return;
        double got = d * acctPrice;
        earned += got; delivered += d; deliveries++; watchdogHits = 0; confirmClicks = 0;
        msg(mc, "Delivered " + String.format("%,d", d) + " bones ~ " + money(got) + " (" + money(acctPrice) + " each)");
        ping(mc, true);
    }

    static void watchdog(MinecraftClient mc) {
        idleTicks = 0;
        if (++watchdogHits > 5) { stop(mc, "Stuck: no progress after 5 restarts."); return; }
        msg(mc, "Watchdog: no progress for 60 s, restarting the cycle");
        mc.player.closeHandledScreen();
        memPage = -1;
        resetTo(countBones(mc) > 0 ? S.ORDER : S.OPEN_SHOP);
        wait = 3;
    }

    static void ping(MinecraftClient mc, boolean ok) {
        if (!cfgSound || mc.player == null) return;
        mc.player.playSound(ok ? SoundEvents.ENTITY_EXPERIENCE_ORB_PICKUP : SoundEvents.ENTITY_VILLAGER_NO, 1.0f, ok ? 1.2f : 0.8f);
    }

    static String money(double v) {
        double a = Math.abs(v);
        String sign = v < 0 ? "-" : "";
        if (a >= 1e9) return sign + "$" + String.format(java.util.Locale.ROOT, "%.2fB", a / 1e9);
        if (a >= 1e6) return sign + "$" + String.format(java.util.Locale.ROOT, "%.2fM", a / 1e6);
        if (a >= 1e3) return sign + "$" + String.format(java.util.Locale.ROOT, "%.1fK", a / 1e3);
        return sign + "$" + String.format(java.util.Locale.ROOT, "%.0f", a);
    }

    static String clock(long ms) {
        long sec = Math.max(0, ms / 1000);
        return String.format("%02d:%02d:%02d", sec / 3600, (sec / 60) % 60, sec % 60);
    }

    // ------------------------------------------------------------ config file + commands
    static java.nio.file.Path cfgPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("bonebot.properties");
    }

    static void loadConfig() {
        try {
            java.nio.file.Path p = cfgPath();
            if (!java.nio.file.Files.exists(p)) { saveConfig(); return; }
            java.util.Properties pr = new java.util.Properties();
            try (java.io.InputStream in = java.nio.file.Files.newInputStream(p)) { pr.load(in); }
            cfgMinProfit = Double.parseDouble(pr.getProperty("minProfit", "5"));
            cfgMinPrice = Double.parseDouble(pr.getProperty("minPrice", "0"));
            cfgMinQty = Integer.parseInt(pr.getProperty("minQty", "64"));
            cfgSound = Boolean.parseBoolean(pr.getProperty("sound", "true"));
            cfgPanel = Boolean.parseBoolean(pr.getProperty("panel", "true"));
            cfgCompact = Boolean.parseBoolean(pr.getProperty("compact", "false"));
            costPerBone = Double.parseDouble(pr.getProperty("costPerBone", "25"));
        } catch (Exception ignored) { }
    }

    static void saveConfig() {
        try {
            java.util.Properties pr = new java.util.Properties();
            pr.setProperty("minProfit", String.valueOf(cfgMinProfit));
            pr.setProperty("minPrice", String.valueOf(cfgMinPrice));
            pr.setProperty("minQty", String.valueOf(cfgMinQty));
            pr.setProperty("sound", String.valueOf(cfgSound));
            pr.setProperty("panel", String.valueOf(cfgPanel));
            pr.setProperty("compact", String.valueOf(cfgCompact));
            pr.setProperty("costPerBone", String.valueOf(costPerBone));
            try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(cfgPath())) {
                pr.store(out, "BoneBot by Silent");
            }
        } catch (Exception ignored) { }
    }

    static void fb(com.mojang.brigadier.context.CommandContext<FabricClientCommandSource> c, String s) {
        c.getSource().sendFeedback(Text.literal("§e[BoneBot] §r" + s));
    }

    static void registerCommands(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(ClientCommandManager.literal("bonebot")
                .executes(c -> {
                    fb(c, "K = start/stop, J = debug dump of the open menu");
                    fb(c, "/bonebot status");
                    fb(c, "/bonebot minprofit <$>   minimum profit per bone over the shop price (now " + money(cfgMinProfit) + ")");
                    fb(c, "/bonebot minprice <$>    absolute minimum price per bone (now " + money(cfgMinPrice) + ")");
                    fb(c, "/bonebot minqty <n>      skip orders needing fewer bones (now " + cfgMinQty + ")");
                    fb(c, "/bonebot sound <true|false>   /bonebot panel <true|false>   /bonebot compact <true|false>");
                    return 1;
                })
                .then(ClientCommandManager.literal("status").executes(c -> {
                    fb(c, (running ? "RUNNING" : "stopped") + " | " + summary());
                    fb(c, "Buy cost " + money(costPerBone) + "/bone, selling at >= " + money(minPrice()) + ", min qty " + cfgMinQty);
                    return 1;
                }))
                .then(ClientCommandManager.literal("minprofit").then(ClientCommandManager.argument("amount", DoubleArgumentType.doubleArg(0)).executes(c -> {
                    cfgMinProfit = DoubleArgumentType.getDouble(c, "amount"); saveConfig();
                    fb(c, "Min profit per bone: " + money(cfgMinProfit) + " (sell at >= " + money(minPrice()) + ")");
                    return 1;
                })))
                .then(ClientCommandManager.literal("minprice").then(ClientCommandManager.argument("amount", DoubleArgumentType.doubleArg(0)).executes(c -> {
                    cfgMinPrice = DoubleArgumentType.getDouble(c, "amount"); saveConfig();
                    fb(c, "Min price per bone: " + money(cfgMinPrice) + " (sell at >= " + money(minPrice()) + ")");
                    return 1;
                })))
                .then(ClientCommandManager.literal("minqty").then(ClientCommandManager.argument("amount", IntegerArgumentType.integer(0)).executes(c -> {
                    cfgMinQty = IntegerArgumentType.getInteger(c, "amount"); saveConfig();
                    fb(c, "Orders needing fewer than " + cfgMinQty + " bones are skipped");
                    return 1;
                })))
                .then(ClientCommandManager.literal("sound").then(ClientCommandManager.argument("on", BoolArgumentType.bool()).executes(c -> {
                    cfgSound = BoolArgumentType.getBool(c, "on"); saveConfig();
                    fb(c, "Sounds " + (cfgSound ? "on" : "off"));
                    return 1;
                })))
                .then(ClientCommandManager.literal("panel").then(ClientCommandManager.argument("on", BoolArgumentType.bool()).executes(c -> {
                    cfgPanel = BoolArgumentType.getBool(c, "on"); saveConfig();
                    fb(c, "Panel " + (cfgPanel ? "on" : "off"));
                    return 1;
                })))
                .then(ClientCommandManager.literal("compact").then(ClientCommandManager.argument("on", BoolArgumentType.bool()).executes(c -> {
                    cfgCompact = BoolArgumentType.getBool(c, "on"); saveConfig();
                    fb(c, "Compact panel " + (cfgCompact ? "on" : "off"));
                    return 1;
                }))));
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

    static void dump(MinecraftClient mc) { dump(mc, 54); }

    static void dump(MinecraftClient mc, int limit) {
        if (mc.player == null) return;
        ScreenHandler h = handler(mc);
        if (h == null) { chat(mc, "Open a GUI first, then press J."); return; }
        chat(mc, "Title: " + mc.currentScreen.getTitle().getString());
        int shown = 0;
        for (Slot s : h.slots) {
            if (s.inventory instanceof PlayerInventory || s.getStack().isEmpty()) continue;
            if (shown++ >= limit) break;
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
