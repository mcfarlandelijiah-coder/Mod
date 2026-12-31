package di;

import com.google.gson.*;
import com.mojang.brigadier.arguments.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

public class DonutInvest implements ClientModInitializer {
    static class Holding { String item; long qty; double paid; }
    static class Config { String key = ""; boolean hud = true; List<String> watch = new CopyOnWriteArrayList<>(List.of("diamond", "netherite_ingot", "ancient_debris", "elytra", "totem_of_undying", "shulker_shell", "golden_apple", "obsidian", "ender_pearl", "gunpowder")); List<Holding> holdings = new CopyOnWriteArrayList<>(); }

    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("donutinvest.json");
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final HttpClient http = HttpClient.newHttpClient();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "donutinvest"); t.setDaemon(true); return t;
    });
    private Config cfg = new Config();
    private volatile List<String> lines = List.of("Donut Invest: run /dinv key <your key>");
    private int ticks;
    private boolean openMenu;

    @Override public void onInitializeClient() {
        try {
            if (Files.exists(file)) {
                Config c = gson.fromJson(Files.readString(file), Config.class);
                c.holdings = new CopyOnWriteArrayList<>(c.holdings);
                c.watch = new CopyOnWriteArrayList<>(c.watch);
                cfg = c;
            }
        } catch (Exception e) { lines = List.of("Donut Invest: config file is broken"); }

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (openMenu) { openMenu = false; mc.gui.setScreen(new FlipScreen()); }
            if (mc.player != null && ticks-- <= 0) refresh();
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("donutinvest", "hud"), (g, delta) -> {
            if (!cfg.hud) return;
            int y = 6;
            for (String s : lines) { g.text(Minecraft.getInstance().font, s, 6, y, 0xFFFFFFFF); y += 10; }
        });

        ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(literal("dinv")
            .then(literal("key").then(argument("key", StringArgumentType.greedyString()).executes(c -> {
                cfg.key = StringArgumentType.getString(c, "key").trim();
                return done(c.getSource(), "API key saved");
            })))
            .then(literal("add").then(argument("item", StringArgumentType.word())
                .then(argument("qty", LongArgumentType.longArg(0))
                .then(argument("paidEach", DoubleArgumentType.doubleArg(0)).executes(c -> {
                    Holding h = new Holding();
                    h.item = StringArgumentType.getString(c, "item").toLowerCase(Locale.ROOT);
                    h.qty = LongArgumentType.getLong(c, "qty");
                    h.paid = DoubleArgumentType.getDouble(c, "paidEach");
                    cfg.holdings.removeIf(o -> o.item.equals(h.item));
                    cfg.holdings.add(h);
                    return done(c.getSource(), "Tracking " + h.item);
                })))))
            .then(literal("remove").then(argument("item", StringArgumentType.word()).executes(c -> {
                String item = StringArgumentType.getString(c, "item").toLowerCase(Locale.ROOT);
                cfg.holdings.removeIf(o -> o.item.equals(item));
                return done(c.getSource(), "Removed " + item);
            })))
            .then(literal("menu").executes(c -> { openMenu = true; return 1; }))
            .then(literal("watch").then(argument("item", StringArgumentType.word()).executes(c -> {
                String item = StringArgumentType.getString(c, "item").toLowerCase(Locale.ROOT);
                if (!cfg.watch.remove(item)) cfg.watch.add(0, item);
                return done(c.getSource(), (cfg.watch.contains(item) ? "Added to" : "Removed from") + " menu: " + item);
            })))
            .then(literal("hud").executes(c -> { cfg.hud = !cfg.hud; return done(c.getSource(), "HUD toggled"); }))
            .then(literal("refresh").executes(c -> done(c.getSource(), "Refreshing")))));
    }

    private int done(FabricClientCommandSource source, String message) {
        try { Files.writeString(file, gson.toJson(cfg)); }
        catch (Exception e) { message = "Could not save config"; }
        source.sendFeedback(Component.literal(message));
        ticks = 0;
        return 1;
    }

    private void refresh() {
        ticks = 20 * 60;
        if (cfg.key.isEmpty()) return;
        String name = Minecraft.getInstance().getUser().getName();
        worker.submit(() -> {
            try {
                List<String> out = new ArrayList<>();
                double money = get("stats/" + name, null).getAsJsonObject("result").get("money").getAsDouble();
                double value = 0, cost = 0;
                for (Holding h : cfg.holdings) {
                    Double price = lowest(h.item);
                    if (price == null) { out.add(h.item + ": no listing found"); continue; }
                    if (h.qty == 0) { out.add(h.item + ": " + fmt(price) + " each"); continue; }
                    value += price * h.qty;
                    cost += h.paid * h.qty;
                    out.add(h.item + " x" + h.qty + ": " + fmt(price) + " each, P/L " + fmt((price - h.paid) * h.qty));
                }
                out.add(0, "Balance: $" + fmt(money));
                out.add(1, "Investments: $" + fmt(value) + " (P/L " + fmt(value - cost) + ")");
                lines = out;
            } catch (Exception e) { lines = List.of("Donut Invest error: " + e.getMessage()); }
        });
    }

    record Flip(String item, double buy, double sell) { double profit() { return sell - buy; } }

    /** Compares the cheapest listing with the median of recent sales. */
    private List<Flip> scan() throws Exception {
        Map<String, List<Double>> sales = new HashMap<>();
        for (int page = 1; page <= 10; page++) {
            for (JsonElement e : get("auction/transactions/" + page, null).getAsJsonArray("result")) {
                JsonObject sale = e.getAsJsonObject();
                JsonObject stack = sale.getAsJsonObject("item");
                double each = sale.get("price").getAsDouble() / Math.max(1, stack.get("count").getAsInt());
                sales.computeIfAbsent(stack.get("id").getAsString(), k -> new ArrayList<>()).add(each);
            }
        }
        List<Flip> flips = new ArrayList<>();
        for (String item : cfg.watch) {
            List<Double> sold = sales.get("minecraft:" + item);
            if (sold == null || sold.size() < 3) continue;
            Double buy = lowest(item);
            if (buy == null) continue;
            Collections.sort(sold);
            flips.add(new Flip(item, buy, sold.get(sold.size() / 2)));
        }
        flips.sort(Comparator.comparingDouble((Flip f) -> f.profit() / Math.max(1, f.buy())).reversed());
        return flips;
    }

    class FlipScreen extends Screen {
        private List<Flip> flips = List.of();
        private String status = "";
        private boolean started;

        FlipScreen() { super(Component.literal("Donut Flips")); }

        @Override protected void init() {
            if (!started) { started = true; load(); }
            int w = Math.min(360, width - 20), x = (width - w) / 2, y = 10;
            addRenderableWidget(Button.builder(Component.literal(status), b -> load()).bounds(x, y, w, 20).build());
            for (Flip f : flips.subList(0, Math.min(flips.size(), Math.max(0, (height - 40) / 20)))) {
                y += 20;
                String text = f.item() + ": buy " + fmt(f.buy()) + ", sells " + fmt(f.sell()) + ", "
                    + (f.profit() > 0 ? "+" : "") + fmt(f.profit());
                addRenderableWidget(Button.builder(Component.literal(text), b -> {
                    minecraft.gui.setScreen(null);
                    minecraft.player.connection.sendCommand("ah " + f.item().replace('_', ' '));
                }).bounds(x, y, w, 20).build());
            }
        }

        private void load() {
            if (cfg.key.isEmpty()) { status = "Set your key first: /dinv key <key>"; return; }
            if (status.startsWith("Scanning")) return;
            status = "Scanning...";
            worker.submit(() -> {
                List<Flip> found = List.of();
                String message;
                try {
                    found = scan();
                    message = found.isEmpty() ? "Not enough recent sales. Click to retry" : "Flips, best % first (click to rescan)";
                } catch (Exception e) { message = "Error: " + e.getMessage() + " (click to retry)"; }
                List<Flip> result = found;
                String text = message;
                Minecraft.getInstance().execute(() -> {
                    flips = result;
                    status = text;
                    if (Minecraft.getInstance().gui.screen() == this) rebuildWidgets();
                });
            });
            if (!flips.isEmpty()) rebuildWidgets();
        }
    }

    private JsonObject get(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.donutsmp.net/v1/" + path))
            .header("Authorization", "Bearer " + cfg.key)
            .header("Content-Type", "application/json")
            .timeout(java.time.Duration.ofSeconds(10))
            .method("GET", body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
            .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new RuntimeException("API returned " + response.statusCode());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    /** Cheapest price per item among the first page of matching auctions. */
    private Double lowest(String item) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("search", item);
        body.addProperty("sort", "lowest_price");
        Double best = null;
        for (JsonElement e : get("auction/list/1", body.toString()).getAsJsonArray("result")) {
            JsonObject listing = e.getAsJsonObject();
            JsonObject stack = listing.getAsJsonObject("item");
            if (!stack.get("id").getAsString().equals("minecraft:" + item)) continue;
            double each = listing.get("price").getAsDouble() / Math.max(1, stack.get("count").getAsInt());
            if (best == null || each < best) best = each;
        }
        return best;
    }

    private static String fmt(double n) {
        double a = Math.abs(n);
        if (a >= 1e9) return String.format(Locale.ROOT, "%.2fB", n / 1e9);
        if (a >= 1e6) return String.format(Locale.ROOT, "%.2fM", n / 1e6);
        if (a >= 1e3) return String.format(Locale.ROOT, "%.1fK", n / 1e3);
        return String.format(Locale.ROOT, "%.0f", n);
    }
}
