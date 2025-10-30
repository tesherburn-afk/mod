package com.autododge.mod;

import com.google.gson.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.scoreboard.Score;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.Mod.EventHandler;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.util.EntityUtils;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.text.NumberFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Mod(modid = AutoDodgeMod.MODID, version = AutoDodgeMod.VERSION, clientSideOnly = true)
public class AutoDodgeMod {

    public static final String MODID = "autododgemod";
    public static final String VERSION = "3.0";

    // ---------- Core ----------
    private static final Minecraft mc = Minecraft.getMinecraft();

    // ---------- UI (ASCII-only, modern) ----------
    private static final String PREFIX =
            EnumChatFormatting.DARK_GRAY + "[" +
            EnumChatFormatting.AQUA + "" + EnumChatFormatting.BOLD + "Big" +
            EnumChatFormatting.GRAY + "" + EnumChatFormatting.BOLD + "Mod" +
            EnumChatFormatting.DARK_GRAY + "] " + EnumChatFormatting.RESET;

    private static String color(String text, EnumChatFormatting col) { return col + text + EnumChatFormatting.RESET; }
    private static void sendPrivate(String text) {
        if (mc.thePlayer == null) return;
        mc.addScheduledTask(() -> mc.thePlayer.addChatMessage(new ChatComponentText(PREFIX + text)));
    }
    private static void sendTo(ICommandSender sender, String text) {
        if (sender == null) { sendPrivate(text); return; }
        mc.addScheduledTask(() -> sender.addChatMessage(new ChatComponentText(PREFIX + text)));
    }

    // ---------- Settings / Config ----------
    private static final File CFG = new File(Minecraft.getMinecraft().mcDataDir, "autododgemod_config.json");
    private static String hypixelApiKey = "";
    private static boolean compactMode = false;
    private static boolean loggingEnabled = true;
    private static double epsilon = 0.01; // movement threshold (blocks)
    private static boolean autoDodgeEnabled = false;
    private static int minRange = 0;  // ms
    private static int maxRange = 0;  // ms

    private static void saveCfg() {
        JsonObject o = new JsonObject();
        o.addProperty("hypixelApiKey", hypixelApiKey);
        o.addProperty("compactMode", compactMode);
        o.addProperty("loggingEnabled", loggingEnabled);
        o.addProperty("epsilon", epsilon);
        o.addProperty("autoDodgeEnabled", autoDodgeEnabled);
        o.addProperty("minRange", minRange);
        o.addProperty("maxRange", maxRange);
        try (FileWriter w = new FileWriter(CFG)) {
            new GsonBuilder().setPrettyPrinting().create().toJson(o, w);
        } catch (IOException ignored) {}
    }
    private static void loadCfg() {
        if (!CFG.exists()) return;
        try (FileReader r = new FileReader(CFG)) {
            JsonObject o = new JsonParser().parse(r).getAsJsonObject();
            if (o.has("hypixelApiKey")) hypixelApiKey = o.get("hypixelApiKey").getAsString();
            if (o.has("compactMode")) compactMode = o.get("compactMode").getAsBoolean();
            if (o.has("loggingEnabled")) loggingEnabled = o.get("loggingEnabled").getAsBoolean();
            if (o.has("epsilon")) epsilon = Math.max(0, o.get("epsilon").getAsDouble());
            if (o.has("autoDodgeEnabled")) autoDodgeEnabled = o.get("autoDodgeEnabled").getAsBoolean();
            if (o.has("minRange")) minRange = o.get("minRange").getAsInt();
            if (o.has("maxRange")) maxRange = o.get("maxRange").getAsInt();
        } catch (Exception ignored) {}
    }

    // ---------- Runtime state ----------
    private static class Track {
        final long startMs;     // when the JOIN chat was seen
        boolean attached;       // entity found
        double x, y, z, yaw, pitch; // initial snapshot once entity appears
        Track(long startMs){ this.startMs = startMs; }
    }

    // Start timer on JOIN (even if entity doesn't exist yet)
    private static final Map<String, Track> pending = new ConcurrentHashMap<>();   // name -> track (no entity yet)
    private static final Map<String, Track> tracking = new ConcurrentHashMap<>();  // name -> track (entity attached)

    // Opponent memory
    private static final Set<String> currentOpponents = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<String> previousOpponents = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    // ---------- API infra ----------
    private static final ExecutorService EXEC = Executors.newFixedThreadPool(3);

    private static JsonObject callAPI(String endpoint, Map<String,String> params) throws IOException {
        if (hypixelApiKey.isEmpty()) { sendPrivate(color("Set API key with /setapi <key>", EnumChatFormatting.RED)); return null; }
        try (CloseableHttpClient http = HttpClients.createDefault()) {
            URIBuilder ub = new URIBuilder("https://api.hypixel.net/" + endpoint);
            ub.addParameter("key", hypixelApiKey);
            for (Map.Entry<String,String> e : params.entrySet()) ub.addParameter(e.getKey(), e.getValue());
            HttpGet req = new HttpGet(ub.build());
            HttpResponse res = http.execute(req);
            String body = EntityUtils.toString(res.getEntity());
            if (res.getStatusLine().getStatusCode() == 200) return new JsonParser().parse(body).getAsJsonObject();
        } catch (Exception e) { throw new IOException(e.getMessage(), e); }
        return null;
    }
    private static String getUUID(String name) throws IOException {
        try (CloseableHttpClient http = HttpClients.createDefault()) {
            HttpGet req = new HttpGet("https://api.mojang.com/users/profiles/minecraft/" + name);
            HttpResponse res = http.execute(req);
            String body = EntityUtils.toString(res.getEntity());
            if (res.getStatusLine().getStatusCode() == 200) {
                JsonObject o = new JsonParser().parse(body).getAsJsonObject();
                return o.get("id").getAsString();
            }
        }
        return null;
    }
    @FunctionalInterface private interface APICall { JsonObject call(String uuid) throws IOException; }
    private static void exec(ICommandSender s, String player, APICall api, Consumer<JsonObject> ok) {
        EXEC.submit(() -> {
            try {
                String uuid = getUUID(player);
                if (uuid == null) { sendTo(s, color("Player not found.", EnumChatFormatting.RED)); return; }
                JsonObject result = api.call(uuid);
                if (result == null) { sendTo(s, color("No data.", EnumChatFormatting.RED)); return; }
                ok.accept(result);
            } catch (IOException e) { sendTo(s, color("API error: " + e.getMessage(), EnumChatFormatting.RED)); }
        });
    }

    // ---------- Scoreboard helpers ----------
    private static String currentMapFromSidebar() {
        if (mc.theWorld == null) return null;
        Scoreboard sb = mc.theWorld.getScoreboard();
        if (sb == null) return null;
        ScoreObjective obj = sb.getObjectiveInDisplaySlot(1);
        if (obj == null) return null;
        List<Score> scores = new ArrayList<>(sb.getSortedScores(obj));
        scores.sort((a,b) -> Integer.compare(b.getScorePoints(), a.getScorePoints()));
        for (Score sc : scores) {
            String line = EnumChatFormatting.getTextWithoutFormattingCodes(sc.getPlayerName()).trim();
            if (line.toLowerCase(Locale.ROOT).startsWith("map:")) {
                String name = line.substring(4).trim();
                if (!name.isEmpty()) return name;
            }
        }
        return null;
    }

    // ---------- Patterns ----------
    private static final Pattern JOIN_RE = Pattern.compile("^([A-Za-z0-9_]{1,16}) has joined \\(\\d+/\\d+\\)!$");
    private static final Pattern OPPONENTS_RE = Pattern.compile("^(?:Opponent|Opponents): (.+)$");

    // ---------- Bridge submodes ----------
    private static final Map<String,String> BRIDGE_MODE_KEYS;
    static {
        Map<String,String> m = new HashMap<>();
        m.put("bridge1","bridge_duel");     m.put("b1","bridge_duel");
        m.put("bridge2","bridge_doubles");  m.put("b2","bridge_doubles");
        m.put("bridge3","bridge_threes");   m.put("b3","bridge_threes");
        m.put("bridge4","bridge_fours");    m.put("b4","bridge_fours");
        m.put("bridge22","bridge_2v2v2v2"); m.put("b22","bridge_2v2v2v2");
        m.put("bridge33","bridge_3v3v3v3"); m.put("b33","bridge_3v3v3v3");
        BRIDGE_MODE_KEYS = Collections.unmodifiableMap(m);
    }

    // ---------- Init ----------
    @EventHandler
    public void init(FMLInitializationEvent e) {
        MinecraftForge.EVENT_BUS.register(this);
        ClientCommandHandler.instance.registerCommand(new SetAPI());
        ClientCommandHandler.instance.registerCommand(new AutoDodgeCmd());
        ClientCommandHandler.instance.registerCommand(new StatusCmd());
        ClientCommandHandler.instance.registerCommand(new StatsCmd("sc"));
        ClientCommandHandler.instance.registerCommand(new StatsCmd("statscheck"));
        ClientCommandHandler.instance.registerCommand(new StatsCmd("stats"));
        ClientCommandHandler.instance.registerCommand(new BigModCmd());
        loadCfg();
        sendPrivate(color("BigMod AutoDodge v" + VERSION, EnumChatFormatting.AQUA) + color(" loaded", EnumChatFormatting.GRAY));
    }

    // ---------- Chat events ----------
    @SubscribeEvent
    public void onChat(net.minecraftforge.client.event.ClientChatReceivedEvent e) {
        final String raw = e.message.getUnformattedText();
        final String msgText = EnumChatFormatting.getTextWithoutFormattingCodes(raw).trim();

        // Opponent(s) list (rank-aware) -> auto stats + remember for next queue
        Matcher opp = OPPONENTS_RE.matcher(msgText);
        if (opp.matches()) {
            previousOpponents.clear();
            previousOpponents.addAll(currentOpponents);
            currentOpponents.clear();
            List<String> names = parseOpponents(opp.group(1));
            for (String n : names) {
                if (n.isEmpty()) continue;
                currentOpponents.add(n);
                autoStatCheckBridgeOverall(n);
            }
            if (!currentOpponents.isEmpty() && !compactMode)
                sendPrivate(color("Opponents: ", EnumChatFormatting.GRAY) + color(joinList(currentOpponents), EnumChatFormatting.AQUA));
            return;
        }

        // JOIN line -> start timer immediately (Option A: track everyone except self)
        Matcher j = JOIN_RE.matcher(msgText);
        if (j.matches()) {
            String name = j.group(1);
            if (mc.thePlayer != null && name.equalsIgnoreCase(mc.thePlayer.getName())) return;
            pending.put(name, new Track(System.currentTimeMillis()));
            // also check previous opponent same-map right away
            if (!previousOpponents.isEmpty()) for (String po : previousOpponents) checkPrevOpponentSameMap(po);
        }
    }

    // Parse "Name, [VIP] Other, [MVP++] Third" -> ["Name","Other","Third"]
    private static List<String> parseOpponents(String rawList) {
        String[] parts = rawList.split(",\\s*");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            p = p.trim();
            if (p.startsWith("[") && p.contains("]")) {
                int i = p.indexOf(']');
                if (i >= 0 && i + 1 < p.length()) p = p.substring(i + 1).trim();
            }
            out.add(p);
        }
        return out;
    }

    // ---------- Per-tick: attach entities & detect first movement ----------
    @SubscribeEvent
    public void onTick(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END || mc.theWorld == null) return;

        // 1) Try to attach pending tracks to actual entities as soon as they appear
        if (!pending.isEmpty()) {
            for (Iterator<Map.Entry<String, Track>> it = pending.entrySet().iterator(); it.hasNext();) {
                Map.Entry<String, Track> en = it.next();
                final String name = en.getKey();
                final Track tr = en.getValue();
                EntityPlayer ep = mc.theWorld.getPlayerEntityByName(name);
                if (ep != null) {
                    // snapshot initial pose and start tracking
                    tr.attached = true;
                    tr.x = ep.posX; tr.y = ep.posY; tr.z = ep.posZ;
                    tr.yaw = ep.rotationYaw; tr.pitch = ep.rotationPitch;
                    tracking.put(name, tr);
                    it.remove();
                }
            }
        }

        // 2) For attached tracks, watch for first movement/rotation
        if (!tracking.isEmpty()) {
            for (Iterator<Map.Entry<String, Track>> it = tracking.entrySet().iterator(); it.hasNext();) {
                Map.Entry<String, Track> en = it.next();
                final String name = en.getKey();
                final Track t = en.getValue();
                EntityPlayer p = mc.theWorld.getPlayerEntityByName(name);
                if (p == null) continue;

                double dx = Math.abs(p.posX - t.x);
                double dy = Math.abs(p.posY - t.y);
                double dz = Math.abs(p.posZ - t.z);
                double dyaw = Math.abs(p.rotationYaw - t.yaw);
                double dpitch = Math.abs(p.rotationPitch - t.pitch);

                if (dx >= epsilon || dy >= epsilon || dz >= epsilon || dyaw > 0.5 || dpitch > 0.5) {
                    long ms = Math.max(0L, System.currentTimeMillis() - t.startMs);
                    sendPrivate(color(name, EnumChatFormatting.AQUA) +
                            color(" loaded in ", EnumChatFormatting.GRAY) +
                            color(ms + "ms", EnumChatFormatting.GOLD));
                    it.remove();

                    if (autoDodgeEnabled && (ms < minRange || ms > maxRange) && mc.thePlayer != null) {
                        mc.thePlayer.sendChatMessage("/lobby duels");
                        sendPrivate(color("AutoDodge: ", EnumChatFormatting.RED) + color(name + " load " + ms + "ms", EnumChatFormatting.YELLOW));
                    }
                }
            }
        }
    }

    // ---------- Auto stats (Bridge overall) ----------
    private static void autoStatCheckBridgeOverall(final String name) {
        EXEC.submit(() -> {
            try {
                String uuid = getUUID(name);
                if (uuid == null) { sendPrivate(color("Could not find UUID for " + name, EnumChatFormatting.RED)); return; }
                JsonObject root = callAPI("player", Collections.singletonMap("uuid", uuid));
                if (root == null || !root.has("player")) { sendPrivate(color("No data for " + name, EnumChatFormatting.RED)); return; }
                JsonObject player = root.getAsJsonObject("player");
                JsonObject stats = (player != null && player.has("stats") && player.get("stats").isJsonObject())
                        ? player.getAsJsonObject("stats") : null;
                JsonObject duels = (stats != null && stats.has("Duels") && stats.get("Duels").isJsonObject())
                        ? stats.getAsJsonObject("Duels") : null;
                if (duels == null) { sendPrivate(color(name, EnumChatFormatting.AQUA) + color(" has no Duels stats.", EnumChatFormatting.GRAY)); return; }

                int wins = 0, losses = 0, ws = 0;
                for (Map.Entry<String, JsonElement> e : duels.entrySet()) {
                    String k = e.getKey().toLowerCase(Locale.ROOT);
                    if (!e.getValue().isJsonPrimitive()) continue;
                    if (k.contains("bridge") && k.endsWith("_wins"))   wins   += safeInt(e.getValue());
                    if (k.contains("bridge") && k.endsWith("_losses")) losses += safeInt(e.getValue());
                    if (k.contains("bridge") && k.endsWith("_winstreak")) ws = Math.max(ws, safeInt(e.getValue()));
                }
                double wl = (losses == 0) ? (double) wins : wins / (double) losses;
                NumberFormat nf = NumberFormat.getIntegerInstance(Locale.UK);
                String line = color(name, EnumChatFormatting.AQUA) + " " +
                        color("Bridge ", EnumChatFormatting.WHITE) +
                        color("W:", EnumChatFormatting.GRAY) + color(nf.format(wins), EnumChatFormatting.GOLD) + " " +
                        color("L:", EnumChatFormatting.GRAY) + color(nf.format(losses), EnumChatFormatting.GOLD) + " " +
                        color("W/L:", EnumChatFormatting.GRAY) + color(String.format(Locale.UK, "%.2f", wl), EnumChatFormatting.GOLD) + " " +
                        color("WS:", EnumChatFormatting.GRAY) + color(nf.format(ws), EnumChatFormatting.GOLD);
                sendPrivate(line);
            } catch (Exception ignored) {}
        });
    }

    // ---------- Previous opponent same-map detector ----------
    private static void checkPrevOpponentSameMap(final String name) {
        EXEC.submit(() -> {
            try {
                String uuid = getUUID(name);
                if (uuid == null) return;
                JsonObject root = callAPI("status", Collections.singletonMap("uuid", uuid));
                if (root == null || !root.has("session")) return;
                JsonObject session = root.getAsJsonObject("session");
                boolean online = session.has("online") && session.get("online").getAsBoolean();
                if (!online) return;
                String map = session.has("map") ? session.get("map").getAsString() : "N/A";
                String myMap = currentMapFromSidebar();
                if (myMap != null && map != null && myMap.equalsIgnoreCase(map)) {
                    sendPrivate(color(name, EnumChatFormatting.AQUA) +
                            color(" detected on the same map ", EnumChatFormatting.GRAY) +
                            color("(" + map + ")", EnumChatFormatting.GOLD));
                }
            } catch (Exception ignored) {}
        });
    }

    // ---------- Commands ----------
    public static class SetAPI extends CommandBase {
        @Override public String getCommandName() { return "setapi"; }
        @Override public String getCommandUsage(ICommandSender s) { return "/setapi <key>"; }
        @Override public void processCommand(ICommandSender s, String[] a) {
            if (a.length != 1) { sendTo(s, color("Usage: /setapi <key>", EnumChatFormatting.RED)); return; }
            hypixelApiKey = a[0].trim(); saveCfg();
            sendTo(s, color("API key saved.", EnumChatFormatting.GREEN));
        }
        @Override public int getRequiredPermissionLevel() { return 0; }
    }

    public static class AutoDodgeCmd extends CommandBase {
        @Override public String getCommandName() { return "autododge"; }
        @Override public String getCommandUsage(ICommandSender s) { return "/autododge [set <min> <max> | epsilon <value>]"; }
        @Override public void processCommand(ICommandSender s, String[] a) {
            if (a.length == 0) {
                autoDodgeEnabled = !autoDodgeEnabled; saveCfg();
                sendTo(s, color("AutoDodge ", EnumChatFormatting.GRAY) + color(autoDodgeEnabled ? "Enabled" : "Disabled", EnumChatFormatting.AQUA));
                return;
            }
            if (a.length == 3 && a[0].equalsIgnoreCase("set")) {
                try {
                    int mi = Integer.parseInt(a[1]); int ma = Integer.parseInt(a[2]);
                    if (mi < 0 || ma < mi) { sendTo(s, color("Invalid range.", EnumChatFormatting.RED)); return; }
                    minRange = mi; maxRange = ma; saveCfg();
                    sendTo(s, color("Range: ", EnumChatFormatting.GRAY) + color(minRange + "-" + maxRange + "ms", EnumChatFormatting.GOLD));
                } catch (Exception ex) { sendTo(s, color("Usage: /autododge set <min> <max>", EnumChatFormatting.RED)); }
                return;
            }
            if (a.length == 2 && a[0].equalsIgnoreCase("epsilon")) {
                try {
                    double v = Double.parseDouble(a[1]);
                    if (v < 0) v = 0;
                    epsilon = v; saveCfg();
                    sendTo(s, color("Epsilon: ", EnumChatFormatting.GRAY) + color(String.format(Locale.UK,"%.3f",epsilon), EnumChatFormatting.GOLD));
                } catch (Exception ex) { sendTo(s, color("Usage: /autododge epsilon <value>", EnumChatFormatting.RED)); }
                return;
            }
            sendTo(s, color("Usage: /autododge [set <min> <max> | epsilon <value>]", EnumChatFormatting.RED));
        }
        @Override public int getRequiredPermissionLevel() { return 0; }
        @Override public List<String> addTabCompletionOptions(ICommandSender s, String[] a, BlockPos p) {
            if (a.length == 1) return getListOfStringsMatchingLastWord(a, "set", "epsilon");
            return Collections.emptyList();
        }
    }

    public static class BigModCmd extends CommandBase {
        @Override public String getCommandName() { return "bigmod"; }
        @Override public String getCommandUsage(ICommandSender s) { return "/bigmod help"; }
        @Override public void processCommand(ICommandSender s, String[] a) {
            if (a.length == 0 || a[0].equalsIgnoreCase("help")) {
                sendTo(s, color("BigMod Commands", EnumChatFormatting.AQUA));
                sendTo(s, color("/setapi <key>", EnumChatFormatting.WHITE) + color("  save Hypixel API key", EnumChatFormatting.GRAY));
                sendTo(s, color("/status <player>", EnumChatFormatting.WHITE) + color("  show current mode & map", EnumChatFormatting.GRAY));
                sendTo(s, color("/sc <mode> <player>", EnumChatFormatting.WHITE) + color("  duels/bridge/b, b1/b2/b3/b4/b22/b33", EnumChatFormatting.GRAY));
                sendTo(s, color("/stats <mode> <player>", EnumChatFormatting.WHITE) + color("  alias of /sc", EnumChatFormatting.GRAY));
                sendTo(s, color("/statscheck <mode> <player>", EnumChatFormatting.WHITE) + color("  alias of /sc", EnumChatFormatting.GRAY));
                sendTo(s, color("/autododge", EnumChatFormatting.WHITE) + color("  toggle; set <min> <max>; epsilon <v>", EnumChatFormatting.GRAY));
                sendTo(s, color("/bigmod version", EnumChatFormatting.WHITE));
                return;
            }
            if (a.length == 1 && a[0].equalsIgnoreCase("version")) {
                sendTo(s, color("BigMod AutoDodge v" + VERSION, EnumChatFormatting.AQUA));
            }
        }
        @Override public int getRequiredPermissionLevel() { return 0; }
        @Override public List<String> addTabCompletionOptions(ICommandSender s, String[] a, BlockPos p) {
            if (a.length == 1) return getListOfStringsMatchingLastWord(a, "help", "version");
            return Collections.emptyList();
        }
    }

    // /status <player>
    public static class StatusCmd extends CommandBase {
        @Override public String getCommandName() { return "status"; }
        @Override public String getCommandUsage(ICommandSender s) { return "/status <player>"; }
        @Override public void processCommand(ICommandSender s, String[] a) {
            if (a.length != 1) { sendTo(s, color("Usage: /status <player>", EnumChatFormatting.RED)); return; }
            final String playerName = a[0];
            exec(s, playerName, uuid -> callAPI("status", Collections.singletonMap("uuid", uuid)), sessionRoot -> {
                JsonObject se = sessionRoot.getAsJsonObject("session");
                boolean online = se.has("online") && se.get("online").getAsBoolean();
                String g = se.has("gameType") ? se.get("gameType").getAsString() : "N/A";
                String m = se.has("mode") ? se.get("mode").getAsString() : "";
                String map = se.has("map") ? se.get("map").getAsString() : "N/A";
                String friendly = friendlyMode(g, m);
                if (!online) sendTo(s, color(playerName, EnumChatFormatting.AQUA) + color(" is offline", EnumChatFormatting.GRAY));
                else sendTo(s, color(playerName, EnumChatFormatting.AQUA) + color(" is in ", EnumChatFormatting.GRAY) +
                        color(friendly, EnumChatFormatting.WHITE) + color(" on ", EnumChatFormatting.GRAY) + color(map, EnumChatFormatting.GOLD));
            });
        }
        @Override public int getRequiredPermissionLevel() { return 0; }
    }
    private static String friendlyMode(String gameType, String rawMode) {
        if (!"DUELS".equalsIgnoreCase(gameType)) return (gameType == null || gameType.isEmpty()) ? "Unknown" : gameType;
        if (rawMode == null) return "Duels";
        switch (rawMode.toUpperCase(Locale.ROOT)) {
            case "BRIDGE_DUEL": return "Bridge 1v1";
            case "BRIDGE_DOUBLES": return "Bridge 2v2";
            case "BRIDGE_THREES": return "Bridge 3v3";
            case "BRIDGE_FOURS": return "Bridge 4v4";
            case "BRIDGE_2V2V2V2": return "Bridge 2v2v2v2";
            case "BRIDGE_3V3V3V3": return "Bridge 3v3v3v3";
            case "BRIDGE_CTF": return "Bridge CTF";
            default: return rawMode.replace('_',' ');
        }
    }

    // /sc, /statscheck, /stats
    public static class StatsCmd extends CommandBase {
        private final String name;
        public StatsCmd(String n){ this.name = n; }
        @Override public String getCommandName() { return name; }
        @Override public String getCommandUsage(ICommandSender s) { return "/" + name + " <mode> <player>"; }

        @Override public void processCommand(ICommandSender s, String[] a) {
            if (a.length != 2) { sendTo(s, color("Usage: /" + name + " <mode> <player>", EnumChatFormatting.RED)); return; }

            final String modeArg = a[0].toLowerCase(Locale.ROOT).trim();
            final String mode = modeArg.equals("b") ? "bridge" : modeArg;
            final String player = a[1].trim();

            exec(s, player, uuid -> callAPI("player", Collections.singletonMap("uuid", uuid)), root -> {
                JsonObject playerObj = root.getAsJsonObject("player");
                JsonObject stats = (playerObj != null && playerObj.has("stats") && playerObj.get("stats").isJsonObject())
                        ? playerObj.getAsJsonObject("stats") : null;
                JsonObject duels = (stats != null && stats.has("Duels") && stats.get("Duels").isJsonObject())
                        ? stats.getAsJsonObject("Duels") : null;

                if (duels == null) { sendTo(s, color("No Duels stats for " + player, EnumChatFormatting.GRAY)); return; }

                NumberFormat nf = NumberFormat.getIntegerInstance(Locale.UK);
                int wins = 0, losses = 0, ws = -1;

                if (mode.equals("duels")) {
                    wins = geti(duels, "wins");
                    losses = geti(duels, "losses");
                    ws = firstInt(duels, "winstreak", "current_winstreak", "overall_winstreak");

                } else if (mode.equals("bridge")) {
                    for (Map.Entry<String, JsonElement> e : duels.entrySet()) {
                        String k = e.getKey().toLowerCase(Locale.ROOT);
                        if (!e.getValue().isJsonPrimitive()) continue;
                        if (k.contains("bridge") && k.endsWith("_wins"))   wins   += safeInt(e.getValue());
                        if (k.contains("bridge") && k.endsWith("_losses")) losses += safeInt(e.getValue());
                        if (k.contains("bridge") && k.endsWith("_winstreak")) ws = Math.max(ws, safeInt(e.getValue()));
                    }

                } else if (BRIDGE_MODE_KEYS.containsKey(mode)) {
                    final String base = BRIDGE_MODE_KEYS.get(mode);
                    wins   = geti(duels, base + "_wins");
                    losses = geti(duels, base + "_losses");
                    ws     = getiOr(duels, base + "_winstreak", -1);

                } else {
                    sendTo(s, color("Invalid mode. Try: duels, bridge, b, b1, bridge2, b22, b33...", EnumChatFormatting.RED));
                    return;
                }

                double wl = (losses == 0) ? (double) wins : wins / (double) losses;
                String wsStr = (ws < 0) ? "N/A" : nf.format(ws);
                String out = color(player, EnumChatFormatting.AQUA) + " " +
                        color("W:", EnumChatFormatting.WHITE) + color(nf.format(wins), EnumChatFormatting.GOLD) + " " +
                        color("L:", EnumChatFormatting.WHITE) + color(nf.format(losses), EnumChatFormatting.GOLD) + " " +
                        color("W/L:", EnumChatFormatting.WHITE) + color(String.format(Locale.UK, "%.2f", wl), EnumChatFormatting.GOLD) + " " +
                        color("Winstreak:", EnumChatFormatting.WHITE) + color(wsStr, EnumChatFormatting.GOLD);
                sendTo(s, out);
            });
        }

        private static int geti(JsonObject o, String k) { return (o.has(k) && o.get(k).isJsonPrimitive()) ? safeInt(o.get(k)) : 0; }
        private static int getiOr(JsonObject o, String k, int fallback) { return (o.has(k) && o.get(k).isJsonPrimitive()) ? safeInt(o.get(k)) : fallback; }
        private static int firstInt(JsonObject o, String... keys) {
            for (String k : keys) if (o.has(k) && o.get(k).isJsonPrimitive()) return safeInt(o.get(k));
            return -1;
        }
        @Override public List<String> addTabCompletionOptions(ICommandSender s, String[] a, BlockPos p) {
            if (a.length == 1) return getListOfStringsMatchingLastWord(a,
                    "duels","bridge","b","b1","bridge1","b2","bridge2","b3","bridge3","b4","bridge4","b22","bridge22","b33","bridge33");
            return Collections.emptyList();
        }
        @Override public int getRequiredPermissionLevel() { return 0; }
    }

    // ---------- Utilities ----------
    private static String joinList(Collection<String> names) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String n : names) { if (!first) sb.append(", "); first = false; sb.append(n); }
        return sb.toString();
    }
    private static int safeInt(JsonElement e) { try { return e.getAsInt(); } catch (Exception ex) { return 0; } }
}
