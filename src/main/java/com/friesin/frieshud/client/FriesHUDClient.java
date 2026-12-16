package com.friesin.frieshud.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class FriesHUDClient implements ClientModInitializer {
    public static KeyBinding openMenuKey;
    public static FriesConfig config = new FriesConfig();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("frieshud.json");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    // Twitch IRC state
    public static final List<String> twitchMessages = new CopyOnWriteArrayList<>();
    public static volatile boolean twitchConnected = false;
    public static volatile int twitchViewers = 1;

    // Giveaway state
    public static boolean giveawayActive = false;
    public static String giveawayPrize = "25M";
    public static String giveawayKeyword = "fries";
    public static int giveawaySecondsLeft = 0;
    public static int giveawayTotalSeconds = 60;
    public static final List<String> giveawayEntrants = new CopyOnWriteArrayList<>();
    public static String giveawayWinner = "None";

    // Auction / Bidding state
    public static boolean auctionActive = false;
    public static String auctionItem = "Spawner";
    public static double currentBid = 1000000;
    public static double minIncrement = 500000;
    public static String highestBidder = "None";
    public static int auctionSecondsLeft = 0;

    // Mini-Games state
    public static String activeGameMode = "NONE"; // NONE, COINFLIP, GUESS, ROLL
    public static String gameStatusText = "No active game";
    public static int secretNumber = 50;
    public static int guessMin = 1, guessMax = 100;
    public static final List<String> headsPlayers = new CopyOnWriteArrayList<>();
    public static final List<String> tailsPlayers = new CopyOnWriteArrayList<>();

    // Orders & Dono state
    public static final List<OrderEntry> orderQueue = new CopyOnWriteArrayList<>();
    public static String alertBannerText = "";
    public static int alertTicks = 0;

    private int tickCounter = 0;
    private static final Pattern PAY_PATTERN = Pattern.compile("You received \\$([0-9,.]+[kmbKMB]?) from ([A-Za-z0-9_]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BAL_PATTERN = Pattern.compile("Balance:\\s*\\$([0-9,.]+[kmbKMB]?)", Pattern.CASE_INSENSITIVE);

    @Override
    public void onInitializeClient() {
        loadConfig();

        openMenuKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "Open FRIES_IN STUDIO",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                "Fries HUD"
        ));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("fries").executes(ctx -> {
                    MinecraftClient.getInstance().send(() -> MinecraftClient.getInstance().setScreen(new FriesStudioScreen(0)));
                    return 1;
                }))
        );

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openMenuKey.wasPressed()) {
                client.setScreen(new FriesStudioScreen(0));
            }
            if (alertTicks > 0) alertTicks--;

            tickCounter++;
            if (tickCounter >= 20) {
                tickCounter = 0;
                if (giveawayActive && giveawaySecondsLeft > 0) {
                    giveawaySecondsLeft--;
                    if (giveawaySecondsLeft == 0) {
                        giveawayActive = false;
                        pickGiveawayWinner();
                    }
                }
                if (auctionActive && auctionSecondsLeft > 0) {
                    auctionSecondsLeft--;
                    if (auctionSecondsLeft == 0) {
                        auctionActive = false;
                    }
                }
            }
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> handleIncomingChat("MC", message.getString()));
        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, timestamp) -> handleIncomingChat("MC", message.getString()));

        HudRenderCallback.EVENT.register((drawContext, tickCounter) -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.player == null || client.options.hudHidden) return;
            if (client.currentScreen instanceof DragHudScreen) return;
            renderAllHuds(drawContext, client.textRenderer);
        });

        startTwitchIrcThread();
    }

    private static void handleIncomingChat(String source, String raw) {
        String clean = raw.replaceAll("§.", "").trim();

        // Detect DonutSMP payments
        if (source.equals("MC")) {
            Matcher payM = PAY_PATTERN.matcher(clean);
            if (payM.find()) {
                String amtStr = payM.group(1);
                String sender = payM.group(2);
                double val = parseMoney(amtStr);
                config.sessionProfit += val;
                config.currentBalance += val;
                if (val > config.biggestDono) {
                    config.biggestDono = val;
                    config.biggestDonoName = sender;
                }
                orderQueue.add(new OrderEntry(sender, "$" + amtStr));
                alertBannerText = "FRY DONO! " + sender + " sent $" + amtStr;
                alertTicks = 90;
                saveConfig();
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc.player != null) {
                    mc.player.playSound(SoundEvents.ENTITY_PLAYER_LEVELUP, 0.8f, 1.3f);
                }
            }
            Matcher balM = BAL_PATTERN.matcher(clean);
            if (balM.find()) {
                config.currentBalance = parseMoney(balM.group(1));
                saveConfig();
            }
        }

        // Extract user & message for giveaways / games / bids
        String user = "Viewer";
        String msg = clean;
        if (clean.contains(": ")) {
            int idx = clean.indexOf(": ");
            String prefix = clean.substring(0, idx);
            String[] parts = prefix.split(" ");
            user = parts[parts.length - 1].replaceAll("[^A-Za-z0-9_]", "");
            msg = clean.substring(idx + 2).trim();
        }

        // Giveaway entry
        if (giveawayActive && !giveawayKeyword.isEmpty() && msg.equalsIgnoreCase(giveawayKeyword)) {
            String tag = "[" + source + "] " + user;
            if (!giveawayEntrants.contains(tag)) {
                giveawayEntrants.add(tag);
            }
        }

        // Auction bid (!bid 5m or !bid 5000000)
        if (auctionActive && msg.toLowerCase().startsWith("!bid ")) {
            double bidVal = parseMoney(msg.substring(5).trim());
            if (bidVal >= currentBid + minIncrement) {
                currentBid = bidVal;
                highestBidder = "[" + source + "] " + user;
                if (auctionSecondsLeft <= 5) auctionSecondsLeft += 5;
            }
        }

        // Coinflip entry
        if (activeGameMode.equals("COINFLIP")) {
            String tag = "[" + source + "] " + user;
            if (msg.equalsIgnoreCase("!heads") && !headsPlayers.contains(tag) && !tailsPlayers.contains(tag)) {
                headsPlayers.add(tag);
            } else if (msg.equalsIgnoreCase("!tails") && !tailsPlayers.contains(tag) && !headsPlayers.contains(tag)) {
                tailsPlayers.add(tag);
            }
        }

        // Guess the number
        if (activeGameMode.equals("GUESS")) {
            try {
                int guessed = Integer.parseInt(msg.trim());
                if (guessed == secretNumber) {
                    activeGameMode = "NONE";
                    gameStatusText = "WINNER: " + user + " (" + secretNumber + ")";
                    alertBannerText = user + " GUESSED " + secretNumber + "!";
                    alertTicks = 80;
                }
            } catch (NumberFormatException ignored) {}
        }
    }

    public static void pickGiveawayWinner() {
        if (giveawayEntrants.isEmpty()) {
            giveawayWinner = "No entrants";
        } else {
            giveawayWinner = giveawayEntrants.get(new Random().nextInt(giveawayEntrants.size()));
        }
    }

    private void startTwitchIrcThread() {
        Thread t = new Thread(() -> {
            while (true) {
                try (Socket socket = new Socket("irc.chat.twitch.tv", 6667);
                     BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                     BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                    String nick = "justinfan" + (10000 + new Random().nextInt(80000));
                    writer.write("PASS SCHMOOPIIE\r\n");
                    writer.write("NICK " + nick + "\r\n");
                    writer.write("JOIN #" + config.twitchChannel.toLowerCase() + "\r\n");
                    writer.flush();
                    twitchConnected = true;

                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("PING")) {
                            writer.write("PONG :tmi.twitch.tv\r\n");
                            writer.flush();
                        } else if (line.contains("PRIVMSG")) {
                            int bang = line.indexOf('!');
                            int msgIdx = line.indexOf(" :", 1);
                            if (bang > 1 && msgIdx > bang) {
                                String user = line.substring(1, bang);
                                String chatMsg = line.substring(msgIdx + 2);
                                twitchMessages.add(user + ": " + chatMsg);
                                if (twitchMessages.size() > 8) twitchMessages.remove(0);
                                handleIncomingChat("TW", user + ": " + chatMsg);
                            }
                        }
                    }
                } catch (Exception e) {
                    twitchConnected = false;
                    try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
                }
            }
        }, "FriesTwitchIRC");
        t.setDaemon(true);
        t.start();
    }

    public static void renderAllHuds(DrawContext ctx, TextRenderer tr) {
        float s = config.hudScale;

        // 1. Custom Text & Rules Card
        if (config.showTextHud) {
            List<String> activeLines = new ArrayList<>();
            for (int i = 0; i < config.customLines.length; i++) {
                if (config.lineEnabled[i] && !config.customLines[i].isEmpty()) activeLines.add(config.customLines[i]);
            }
            if (!activeLines.isEmpty()) {
                int w = 155;
                int h = 18 + activeLines.size() * 11;
                drawGlassCard(ctx, config.textX, config.textY, w, h, s, true);
                ctx.getMatrices().push();
                ctx.getMatrices().translate(config.textX, config.textY, 0);
                ctx.getMatrices().scale(s, s, 1f);
                drawFryIcon(ctx, 5, 4);
                ctx.drawTextWithShadow(tr, "§6§l" + config.twitchChannel.toUpperCase(), 16, 4, 0xFFF5B700);
                for (int i = 0; i < activeLines.size(); i++) {
                    ctx.drawTextWithShadow(tr, activeLines.get(i), 6, 16 + i * 11, 0xFFEDEDED);
                }
                ctx.getMatrices().pop();
            }
        }

        // 2. Giveaway Card
        if (config.showGiveawayHud) {
            int w = 150, h = 54;
            drawGlassCard(ctx, config.giveawayX, config.giveawayY, w, h, s, false);
            ctx.getMatrices().push();
            ctx.getMatrices().translate(config.giveawayX, config.giveawayY, 0);
            ctx.getMatrices().scale(s, s, 1f);
            drawFryIcon(ctx, 5, 4);
            ctx.drawTextWithShadow(tr, giveawayActive ? "§6§lGIVEAWAY LIVE" : "§7GIVEAWAY", 16, 4, 0xFFF5B700);
            ctx.drawTextWithShadow(tr, "Prize: §a$" + giveawayPrize + " §7| Key: §e" + giveawayKeyword, 6, 16, 0xFFFFFFFF);
            ctx.drawTextWithShadow(tr, "Entrants: §b" + giveawayEntrants.size() + " §7| Winner: §6" + giveawayWinner, 6, 27, 0xFFFFFFFF);
            // Progress bar
            float pct = giveawayTotalSeconds > 0 ? (float) giveawaySecondsLeft / giveawayTotalSeconds : 0f;
            ctx.fill(6, 40, w - 6, 46, 0x66000000);
            ctx.fill(6, 40, 6 + (int) ((w - 12) * Math.max(0, Math.min(1, pct))), 46, 0xFFE63946);
            ctx.drawTextWithShadow(tr, giveawaySecondsLeft + "s", w - 24, 4, 0xFFFFD166);
            ctx.getMatrices().pop();
        }

        // 3. Balance & Biggest Dono Card
        if (config.showStatsHud) {
            int w = 145, h = 44;
            drawGlassCard(ctx, config.statsX, config.statsY, w, h, s, true);
            ctx.getMatrices().push();
            ctx.getMatrices().translate(config.statsX, config.statsY, 0);
            ctx.getMatrices().scale(s, s, 1f);
            ctx.drawTextWithShadow(tr, "§6§lFRIES STATS", 6, 4, 0xFFF5B700);
            ctx.drawTextWithShadow(tr, "Bal: §a$" + formatMoney(config.currentBalance), 6, 16, 0xFFFFFFFF);
            ctx.drawTextWithShadow(tr, "Top Dono: §e$" + formatMoney(config.biggestDono) + " §7(" + config.biggestDonoName + ")", 6, 28, 0xFFFFFFFF);
            ctx.getMatrices().pop();
        }

        // 4. Order Queue Card
        if (config.showOrdersHud) {
            int count = Math.min(4, orderQueue.size());
            int w = 145, h = 22 + Math.max(1, count) * 11;
            drawGlassCard(ctx, config.ordersX, config.ordersY, w, h, s, false);
            ctx.getMatrices().push();
            ctx.getMatrices().translate(config.ordersX, config.ordersY, 0);
            ctx.getMatrices().scale(s, s, 1f);
            ctx.drawTextWithShadow(tr, "§c§lORDER QUEUE §7(" + orderQueue.size() + ")", 6, 4, 0xFFE63946);
            if (orderQueue.isEmpty()) {
                ctx.drawTextWithShadow(tr, "§7Waiting for /pay...", 6, 16, 0xFFAAAAAA);
            } else {
                for (int i = 0; i < count; i++) {
                    OrderEntry o = orderQueue.get(i);
                    ctx.drawTextWithShadow(tr, "§e" + (i + 1) + ". §f" + o.player + " §a" + o.amount, 6, 16 + i * 11, 0xFFFFFFFF);
                }
            }
            ctx.getMatrices().pop();
        }

        // 5. Twitch Chat Card
        if (config.showTwitchHud) {
            int w = 165, h = 88;
            drawGlassCard(ctx, config.twitchX, config.twitchY, w, h, s, true);
            ctx.getMatrices().push();
            ctx.getMatrices().translate(config.twitchX, config.twitchY, 0);
            ctx.getMatrices().scale(s, s, 1f);
            String dot = twitchConnected ? "§a●" : "§c●";
            ctx.drawTextWithShadow(tr, dot + " §d§lTWITCH §7(" + config.twitchChannel + ")", 6, 4, 0xFFFFFFFF);
            int start = Math.max(0, twitchMessages.size() - 6);
            int row = 0;
            for (int i = start; i < twitchMessages.size(); i++) {
                String m = twitchMessages.get(i);
                if (m.length() > 28) m = m.substring(0, 28) + "..";
                ctx.drawTextWithShadow(tr, m, 6, 17 + row * 11, 0xFFE5E5E5);
                row++;
            }
            ctx.getMatrices().pop();
        }

        // 6. Auction / Mini-Game Live Card
        if (config.showGameHud && (auctionActive || !activeGameMode.equals("NONE") || !gameStatusText.equals("No active game"))) {
            int w = 155, h = 34;
            drawGlassCard(ctx, config.gameX, config.gameY, w, h, s, false);
            ctx.getMatrices().push();
            ctx.getMatrices().translate(config.gameX, config.gameY, 0);
            ctx.getMatrices().scale(s, s, 1f);
            if (auctionActive) {
                ctx.drawTextWithShadow(tr, "§6§lBIDDING: §f" + auctionItem + " §e(" + auctionSecondsLeft + "s)", 6, 4, 0xFFF5B700);
                ctx.drawTextWithShadow(tr, "Top: §a$" + formatMoney(currentBid) + " §7by §b" + highestBidder, 6, 17, 0xFFFFFFFF);
            } else {
                ctx.drawTextWithShadow(tr, "§6§lFRIES GAME: §e" + activeGameMode, 6, 4, 0xFFF5B700);
                ctx.drawTextWithShadow(tr, gameStatusText, 6, 17, 0xFFFFFFFF);
            }
            ctx.getMatrices().pop();
        }

        // Top-Center Donation / Winner Slide Banner
        if (alertTicks > 0 && !alertBannerText.isEmpty()) {
            int sw = MinecraftClient.getInstance().getWindow().getScaledWidth();
            int bw = tr.getWidth(alertBannerText) + 28;
            int bx = (sw - bw) / 2;
            drawGlassCard(ctx, bx, 10, bw, 20, 1.0f, true);
            drawFryIcon(ctx, bx + 5, 15);
            ctx.drawTextWithShadow(tr, "§6§l" + alertBannerText, bx + 17, 16, 0xFFFFD166);
        }
    }

    private static void drawGlassCard(DrawContext ctx, int x, int y, int w, int h, float scale, boolean goldAccent) {
        ctx.getMatrices().push();
        ctx.getMatrices().translate(x, y, 0);
        ctx.getMatrices().scale(scale, scale, 1f);
        int alpha = (int) (config.glassOpacity * 255) << 24;
        int bg = alpha | 0x0B0A0E;
        int border = goldAccent ? 0x99F5B700 : 0x99E63946;
        int topBar = goldAccent ? 0xFFF5B700 : 0xFFE63946;

        ctx.fill(0, 0, w, h, bg);
        // 1px ultra-thin sleek border
        ctx.fill(0, 0, w, 1, topBar);
        ctx.fill(0, h - 1, w, h, border);
        ctx.fill(0, 0, 1, h, border);
        ctx.fill(w - 1, 0, w, h, border);
        ctx.getMatrices().pop();
    }

    private static void drawFryIcon(DrawContext ctx, int x, int y) {
        // Tiny crisp pixel-art French Fry carton
        ctx.fill(x + 1, y, x + 2, y + 4, 0xFFFFD166);
        ctx.fill(x + 3, y - 1, x + 5, y + 4, 0xFFF5B700);
        ctx.fill(x + 6, y, x + 7, y + 4, 0xFFFFE066);
        ctx.fill(x, y + 3, x + 8, y + 8, 0xFFE63946);
    }

    public static double parseMoney(String s) {
        try {
            s = s.replace(",", "").replace("$", "").trim().toLowerCase();
            double mult = 1;
            if (s.endsWith("k")) { mult = 1_000; s = s.substring(0, s.length() - 1); }
            else if (s.endsWith("m")) { mult = 1_000_000; s = s.substring(0, s.length() - 1); }
            else if (s.endsWith("b")) { mult = 1_000_000_000; s = s.substring(0, s.length() - 1); }
            return Double.parseDouble(s) * mult;
        } catch (Exception e) { return 0; }
    }

    public static String formatMoney(double v) {
        if (v >= 1_000_000_000) return String.format(Locale.US, "%.2fB", v / 1_000_000_000.0);
        if (v >= 1_000_000) return String.format(Locale.US, "%.2fM", v / 1_000_000.0);
        if (v >= 1_000) return String.format(Locale.US, "%.1fK", v / 1_000.0);
        return String.format(Locale.US, "%.0f", v);
    }

    public static void loadConfig() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                config = GSON.fromJson(Files.readString(CONFIG_PATH), FriesConfig.class);
                if (config == null) config = new FriesConfig();
            }
        } catch (Exception ignored) {}
    }

    public static void saveConfig() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(config));
        } catch (Exception ignored) {}
    }

    public static class OrderEntry {
        public String player, amount;
        public OrderEntry(String p, String a) { player = p; amount = a; }
    }

    public static class FriesConfig {
        public String twitchChannel = "fries_in";
        public float hudScale = 0.85f;
        public float glassOpacity = 0.78f;
        public boolean showTextHud = true, showGiveawayHud = true, showStatsHud = true, showOrdersHud = true, showTwitchHud = true, showGameHud = true;
        public int textX = 8, textY = 8;
        public int giveawayX = 180, giveawayY = 8;
        public int twitchX = 350, twitchY = 8;
        public int statsX = 8, statsY = 75;
        public int ordersX = 8, ordersY = 128;
        public int gameX = 180, gameY = 70;
        public double currentBalance = 0, biggestDono = 0, sessionProfit = 0;
        public String biggestDonoName = "None";
        public String[] customLines = new String[]{"twitch.tv/fries_in", "NO ORDER NO DELIVER", "Use /pay fries_in to order!", ""};
        public boolean[] lineEnabled = new boolean[]{true, true, true, false};
    }

    // ================= CENTRAL CONTROL STUDIO GUI =================
    public static class FriesStudioScreen extends Screen {
        private int tab;
        private TextFieldWidget field1, field2, field3, field4;

        public FriesStudioScreen(int tab) {
            super(Text.literal("FRIES_IN STUDIO"));
            this.tab = tab;
        }

        @Override
        protected void init() {
            int cx = this.width / 2;
            int top = 36;
            String[] tabs = {"Giveaways", "Bidding", "Mini-Games", "Orders/Dono", "Text & Layout"};
            for (int i = 0; i < tabs.length; i++) {
                final int idx = i;
                this.addDrawableChild(ButtonWidget.builder(Text.literal((tab == i ? "§6§l" : "§7") + tabs[i]), b ->
                        this.client.setScreen(new FriesStudioScreen(idx)))
                        .dimensions(cx - 210 + i * 85, top, 82, 20).build());
            }

            int y = top + 34;
            if (tab == 0) { // Giveaways
                field1 = addInput(cx - 140, y, 90, giveawayPrize, "Prize");
                field2 = addInput(cx - 40, y, 70, String.valueOf(giveawayTotalSeconds), "Seconds");
                field3 = addInput(cx + 40, y, 100, giveawayKeyword, "Keyword");
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§a§lSTART"), b -> {
                    giveawayPrize = field1.getText();
                    try { giveawayTotalSeconds = Integer.parseInt(field2.getText()); } catch (Exception e) { giveawayTotalSeconds = 60; }
                    giveawayKeyword = field3.getText();
                    giveawaySecondsLeft = giveawayTotalSeconds;
                    giveawayEntrants.clear();
                    giveawayWinner = "Rolling...";
                    giveawayActive = true;
                }).dimensions(cx - 140, y + 30, 88, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§c§lSTOP"), b -> giveawayActive = false)
                        .dimensions(cx - 44, y + 30, 88, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§e§lREROLL"), b -> pickGiveawayWinner())
                        .dimensions(cx + 52, y + 30, 88, 20).build());
            } else if (tab == 1) { // Bidding
                field1 = addInput(cx - 140, y, 100, auctionItem, "Item");
                field2 = addInput(cx - 30, y, 85, formatMoney(currentBid), "Start Bid");
                field3 = addInput(cx + 65, y, 75, formatMoney(minIncrement), "Min Inc");
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§a§lSTART BIDDING (30s)"), b -> {
                    auctionItem = field1.getText();
                    currentBid = parseMoney(field2.getText());
                    minIncrement = Math.max(1, parseMoney(field3.getText()));
                    highestBidder = "None";
                    auctionSecondsLeft = 30;
                    auctionActive = true;
                }).dimensions(cx - 140, y + 30, 140, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§c§lEND BID"), b -> auctionActive = false)
                        .dimensions(cx + 10, y + 30, 130, 20).build());
            } else if (tab == 2) { // Mini-Games
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§6Start Coinflip (!heads / !tails)"), b -> {
                    activeGameMode = "COINFLIP";
                    headsPlayers.clear();
                    tailsPlayers.clear();
                    gameStatusText = "Type !heads or !tails!";
                }).dimensions(cx - 140, y, 180, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§eFlip Coin!"), b -> {
                    boolean heads = new Random().nextBoolean();
                    activeGameMode = "NONE";
                    gameStatusText = (heads ? "HEADS" : "TAILS") + " WON! (" + (heads ? headsPlayers.size() : tailsPlayers.size()) + " winners)";
                }).dimensions(cx + 45, y, 95, 20).build());

                this.addDrawableChild(ButtonWidget.builder(Text.literal("§bStart Guess 1-100"), b -> {
                    activeGameMode = "GUESS";
                    secretNumber = 1 + new Random().nextInt(100);
                    gameStatusText = "Guess 1-100 in chat!";
                }).dimensions(cx - 140, y + 28, 135, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§dRoll 1-100 Now"), b -> {
                    int r = 1 + new Random().nextInt(100);
                    activeGameMode = "NONE";
                    gameStatusText = "Rolled: " + r + " / 100";
                }).dimensions(cx + 5, y + 28, 135, 20).build());
            } else if (tab == 3) { // Orders & Dono
                field1 = addInput(cx - 140, y, 110, formatMoney(config.currentBalance), "Set Balance");
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Update Bal"), b -> {
                    config.currentBalance = parseMoney(field1.getText());
                    saveConfig();
                }).dimensions(cx - 25, y, 80, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Reset Top Dono"), b -> {
                    config.biggestDono = 0;
                    config.biggestDonoName = "None";
                    saveConfig();
                }).dimensions(cx + 60, y, 95, 20).build());

                for (int i = 0; i < Math.min(4, orderQueue.size()); i++) {
                    final int idx = i;
                    OrderEntry o = orderQueue.get(i);
                    this.addDrawableChild(ButtonWidget.builder(Text.literal("§aDONE: §f" + o.player + " (" + o.amount + ")"), b -> {
                        orderQueue.remove(idx);
                        this.client.setScreen(new FriesStudioScreen(3));
                    }).dimensions(cx - 140, y + 30 + i * 24, 280, 20).build());
                }
            } else if (tab == 4) { // Text & Layout
                field1 = addInput(cx - 140, y, 135, config.customLines[0], "Line 1");
                field2 = addInput(cx + 5, y, 135, config.customLines[1], "Line 2");
                field3 = addInput(cx - 140, y + 24, 135, config.customLines[2], "Line 3");
                field4 = addInput(cx + 5, y + 24, 135, config.twitchChannel, "Twitch");
                this.addDrawableChild(ButtonWidget.builder(Text.literal("§aSave Text"), b -> {
                    config.customLines[0] = field1.getText();
                    config.customLines[1] = field2.getText();
                    config.customLines[2] = field3.getText();
                    config.twitchChannel = field4.getText();
                    saveConfig();
                }).dimensions(cx - 140, y + 50, 90, 20).build());

                this.addDrawableChild(ButtonWidget.builder(Text.literal("§6§lDRAG & MOVE HUD"), b ->
                        this.client.setScreen(new DragHudScreen()))
                        .dimensions(cx - 42, y + 50, 125, 20).build());

                this.addDrawableChild(ButtonWidget.builder(Text.literal("Scale: " + (int)(config.hudScale * 100) + "%"), b -> {
                    config.hudScale = config.hudScale >= 1.15f ? 0.70f : config.hudScale + 0.15f;
                    saveConfig();
                    this.client.setScreen(new FriesStudioScreen(4));
                }).dimensions(cx + 88, y + 50, 75, 20).build());

                // Toggles row
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Text:" + (config.showTextHud ? "§aON" : "§cOFF")), b -> { config.showTextHud = !config.showTextHud; saveConfig(); this.client.setScreen(new FriesStudioScreen(4)); }).dimensions(cx - 140, y + 76, 68, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Give:" + (config.showGiveawayHud ? "§aON" : "§cOFF")), b -> { config.showGiveawayHud = !config.showGiveawayHud; saveConfig(); this.client.setScreen(new FriesStudioScreen(4)); }).dimensions(cx - 68, y + 76, 68, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Stats:" + (config.showStatsHud ? "§aON" : "§cOFF")), b -> { config.showStatsHud = !config.showStatsHud; saveConfig(); this.client.setScreen(new FriesStudioScreen(4)); }).dimensions(cx + 4, y + 76, 68, 20).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Twitch:" + (config.showTwitchHud ? "§aON" : "§cOFF")), b -> { config.showTwitchHud = !config.showTwitchHud; saveConfig(); this.client.setScreen(new FriesStudioScreen(4)); }).dimensions(cx + 76, y + 76, 68, 20).build());
            }
        }

        private TextFieldWidget addInput(int x, int y, int w, String val, String hint) {
            TextFieldWidget tf = new TextFieldWidget(this.textRenderer, x, y, w, 18, Text.literal(hint));
            tf.setMaxLength(64);
            tf.setText(val);
            this.addDrawableChild(tf);
            return tf;
        }

        @Override
        public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
            int cx = this.width / 2;
            drawGlassCard(ctx, cx - 220, 14, 440, 185, 1.0f, true);
            drawFryIcon(ctx, cx - 210, 20);
            ctx.drawTextWithShadow(this.textRenderer, "§6§lFRIES_IN STUDIO §7| Pro DonutSMP & Twitch Suite", cx - 196, 20, 0xFFF5B700);
            super.render(ctx, mouseX, mouseY, delta);
            if (tab == 0) {
                ctx.drawTextWithShadow(this.textRenderer, "§7Entrants: §b" + giveawayEntrants.size() + "   §7Winner: §6§l" + giveawayWinner, cx - 140, 130, 0xFFFFFFFF);
            } else if (tab == 2) {
                ctx.drawTextWithShadow(this.textRenderer, "§7Status: §e" + gameStatusText, cx - 140, 130, 0xFFFFFFFF);
            }
        }
    }

    // ================= DRAG & DROP HUD EDITOR =================
    public static class DragHudScreen extends Screen {
        private int dragging = -1, offX = 0, offY = 0;

        public DragHudScreen() {
            super(Text.literal("Drag HUD Boxes"));
        }

        @Override
        public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
            renderAllHuds(ctx, this.textRenderer);
            ctx.drawCenteredTextWithShadow(this.textRenderer, "§6§lDRAG ANY BOX TO MOVE  §7|  Press ESC to Save & Exit", this.width / 2, this.height - 22, 0xFFFFFFFF);
            super.render(ctx, mouseX, mouseY, delta);
        }

        @Override
        public boolean mouseClicked(double mx, double my, int btn) {
            int x = (int) mx, y = (int) my;
            int[][] boxes = {
                    {config.textX, config.textY, 155, 55},
                    {config.giveawayX, config.giveawayY, 150, 54},
                    {config.statsX, config.statsY, 145, 44},
                    {config.ordersX, config.ordersY, 145, 55},
                    {config.twitchX, config.twitchY, 165, 88},
                    {config.gameX, config.gameY, 155, 34}
            };
            for (int i = 0; i < boxes.length; i++) {
                if (x >= boxes[i][0] && x <= boxes[i][0] + boxes[i][2] && y >= boxes[i][1] && y <= boxes[i][1] + boxes[i][3]) {
                    dragging = i;
                    offX = x - boxes[i][0];
                    offY = y - boxes[i][1];
                    return true;
                }
            }
            return super.mouseClicked(mx, my, btn);
        }

        @Override
        public boolean mouseDragged(double mx, double my, int btn, double dx, double dy) {
            int nx = (int) mx - offX, ny = (int) my - offY;
            switch (dragging) {
                case 0 -> { config.textX = nx; config.textY = ny; }
                case 1 -> { config.giveawayX = nx; config.giveawayY = ny; }
                case 2 -> { config.statsX = nx; config.statsY = ny; }
                case 3 -> { config.ordersX = nx; config.ordersY = ny; }
                case 4 -> { config.twitchX = nx; config.twitchY = ny; }
                case 5 -> { config.gameX = nx; config.gameY = ny; }
            }
            return super.mouseDragged(mx, my, btn, dx, dy);
        }

        @Override
        public boolean mouseReleased(double mx, double my, int btn) {
            dragging = -1;
            saveConfig();
            return super.mouseReleased(mx, my, btn);
        }
    }
}
