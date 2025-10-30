package com.autododge.mod;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Forge 1.8.9 (stable_20) - single-class client-side mod.
 * - Tracks load time from "has joined (X/X)!" -> first movement (pos or rotation).
 * - Auto stats: /sc, /stats, /statscheck (modes: duels, bridge, b, b1/b2/b3/b4/b22/b33).
 * - /status <player>: shows game type/mode/map (e.g. "Bridge 2v2").
 * - Opponents parsing supports ranks like [VIP], [MVP++].
 * - Previous-opponent same-map ping at next queue.
 * - Modern, ASCII-only chat styling. No weird glyphs.
 */
@Mod(modid = AutoDodgeMod.MODID, version = AutoDodgeMod.VERSION, clientSideOnly = true)
public class AutoDodgeMod {

    public static final String MODID = "autododgemod";
    public static final String VERSION = "2.6";

    // Core
    private static final Minecraft mc = Minecraft.getMinecraft();
    private static final ExecutorService EXEC = Executors.newFixedThreadPool(3);

    // UI (ASCII-only)
    private static final String PREFIX =
            EnumChatFormatting.DARK_GRAY + "[" +
            EnumChatFormatting.AQUA + "" + EnumChatFormatting.BOLD + "Big" +
            EnumChatFormatting.GRAY + "" + EnumChatFormatting.BOLD + "Mod" +
            EnumChatFormatting.DARK_GRAY + "] " + EnumChatFormatting.RESET;

    private static String color(String text, EnumChatFormatting col) { return col + text + EnumChatFormatting.RESET; }
    private static void sendPrivate(String text) {
        if (mc.thePlayer == null) return;
        final String msg = PREFIX + text;
        mc.addScheduledTask(new Runnable() {
            @Override public void run() {
                mc.thePlayer.addChatMessage(new ChatComponentText(msg));
            }
        });
    }
    private static void sendTo(final ICommandSender sender, String text) {
        if (sender == null) { sendPrivate(text); return; }
        final String msg = PREFIX + text;
        mc.addScheduledTask(new Runnable() {
            @Override public void run() {
                sender.addChatMessage(new ChatComponentText(msg));
            }
        });
    }

    // Config
    private static final File CFG = new File(Minecraft.getMinecraft().mcDataDir, "autododgemod_config.json");
    private static String hypixelApiKey = "";
    private static boolean compactMode = false;
    private static boolean loggingEnabled = true;
    private static double epsilon = 0.01; // movement threshold in blocks (super sensitive)
    private static boolean autoDodgeEnabled = false;
    private static int minRange = 0; // ms
    private static int maxRange = 0; // ms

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
            w.write(new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(o));
        } catch (IOException ignored) {}
    }

    // Runtime state
    private static final class Track {
        long startMs;
        Double x, y, z, yaw, pitch; // baseline when entity first appears
        boolean done;
        Track(long start) { this.startMs = start; }
    }
    private static final Map<String, Track> tracking = new ConcurrentHashMap<String, Track>();

    private static final Set<String> currentOpponents = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<String> previousOpponents = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    // Patterns
    // Hypixel line we care about (user confirmed exact format)
    private static final Pattern JOIN_RE = Pattern.compile("^([A-Za-z0-9_]{1,16}) has joined \\(\\d+/\\d+\\)!$");
    // Opponent(s) rank-aware list
    private static final Pattern OPPONENTS_RE = Pattern.compile("^(?:Opponent|Opponents): (.+)$");

    // Bridge submodes
    private static final Map<String,String> BRIDGE_MODE_KEYS;
    static {
        Map<String,String> m = new HashMap<String,String>();
        m.put("bridge1","bridge_duel");     m.put("b1","bridge_duel");
        m.put("bridge2","bridge_doubles");  m.put("b2","bridge_doubles");
        m.put("bridge3","bridge_threes");   m.put("b3","bridge_threes");
        m.put("bridge4","bridge_fours");    m.put("b4","bridge_fours");
        m.put("bridge22","bridge_2v2v2v2"); m.put("b22","bridge_2v2v2v2");
        m.put("bridge33","bridge_3v3v3v3"); m.put("b33","bridge_3v3v3v3");
        BRIDGE_MODE_KEYS = Collections.unmodifiableMap(m);
    }

    // Init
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

    // Chat events
    @SubscribeEvent
    public void onChat(ClientChatReceivedEvent e) {
        final String raw = e.message.getUnformattedText();
        final String msgText = EnumChatFormatting.getTextWithoutFormattingCodes(raw).trim();

        // Opponent(s) detected at start of game
        Matcher opp = OPPONENTS_RE.matcher(msgText);
        if (opp.matches()) {
            previousOpponents.clear();
            previousOpponents.addAll(currentOpponents);
            currentOpponents.clear();

            List<String> names = parseOpponents(opp.group(1));
            for (String n : names) {
                if (n.length() == 0) continue;
                currentOpponents.add(n);
                // Start a load-time track for each named opponent too (if entities spawn with obfuscated names)
                tracking.put(n, new Track(System.currentTimeMillis()));
                // Auto stats (Bridge overall) for each opponent
                autoStatCheckBridgeOverall(n);
            }
            if (!currentOpponents.isEmpty() && !compactMode) {
                sendPrivate(color("Opponents: ", EnumChatFormatting.GRAY) + color(joinList(currentOpponents), EnumChatFormatting.AQUA));
            }
            return;
        }

        // Player joins -> start precise load tracking; also check previous-opponent same-map
        Matcher j = JOIN_RE.matcher(msgText);
        if (j.matches()) {
            final String name = j.group(1);
            if (mc.thePlayer != null && name.equalsIgnoreCase(mc.thePlayer.getName())) return;

            // Start timer at the join line EXACTLY
            tracking.put(name, new Track(System.currentTimeMillis()));

            if (!previousOpponents.isEmpty()) {
                for (String po : previousOpponents) {
                    checkPrevOpponentSameMap(po);
                }
            }
        }
    }

    // Parse "Name, [VIP] Other, [MVP++] Third" -> ["Name","Other","Third"]
    private static List<String> parseOpponents(String rawList) {
        String[] parts = rawList.split(",\\s*");
        List<String> out = new ArrayList<String>();
        for (String p : parts) {
            String s = p.trim();
            if (s.startsWith("[") && s.contains("]")) {
                int idx = s.indexOf(']');
                if (idx >= 0 && idx + 1 < s.length()) s = s.substring(idx + 1).trim();
            }
            out.add(s);
        }
        return out;
    }

    // Movement tick: set baseline when entity first appears; fire on first tiny movement or rotation
    @SubscribeEvent
    public void onTick(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END || mc.theWorld == null) return;

        Iterator<Map.Entry<String, Track>> it = tracking.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Track> en = it.next();
            String name = en.getKey();
            Track t = en.getValue();

            EntityPlayer p = mc.theWorld.getPlayerEntityByName(name);
            if (p == null) continue; // entity not spawned yet; keep waiting while timer runs

            if (t.done) { it.remove(); continue; }

            // First time entity is valid -> capture baseline
            if (t.x == null) {
                t.x = p.posX; t.y = p.posY; t.z = p.posZ;
                t.yaw = (double) p.rotationYaw; t.pitch = (double) p.rotationPitch;
                continue;
            }

            // Trigger on any tiny movement or slight rotation change
            boolean moved =
                    Math.abs(p.posX - t.x) >= epsilon ||
                    Math.abs(p.posY - t.y) >= epsilon ||
                    Math.abs(p.posZ - t.z) >= epsilon ||
                    Math.abs(p.rotationYaw - t.yaw) > 0.01 ||
                    Math.abs(p.rotationPitch - t.pitch) > 0.01;

            if (moved) {
                t.done = true;
                long ms = Math.max(0L, System.currentTimeMillis() - t.startMs);
                sendPrivate(color(name, EnumChatFormatting.AQUA) + color(" loaded in ", EnumChatFormatting.GRAY) + color(ms + "ms", EnumChatFormatting.GOLD));
                it.remove();

                if (autoDodgeEnabled && mc.thePlayer != null && (ms < minRange || ms > maxRange)) {
                    mc.thePlayer.sendChatMessage("/lobby duels");
                    sendPrivate(color("AutoDodge: ", EnumChatFormatting.RED) + color(name + " load " + ms + "ms", EnumChatFormatting.YELLOW));
                }
            }
        }
    }

    // Hypixel API helpers
    private static JsonObject callAPI(String endpoint, Map<String,String> params) throws IOException {
        if (hypixelApiKey == null || hypixelApiKey.length() == 0) {
            sendPrivate(color("Set API key with /setapi <key>", EnumChatFormatting.RED));
            return null;
        }
        try (CloseableHttpClient http = HttpClients.createDefault()) {
            URIBuilder ub = new URIBuilder("https://api.hypixel.net/" + endpoint);
            ub.addParameter("key", hypixelApiKey);
            for (Map.Entry<String,String> e : params.entrySet()) ub.addParameter(e.getKey(), e.getValue());
            HttpGet req = new HttpGet(ub.build());
            HttpResponse res = http.execute(req);
            String body = EntityUtils.toString(res.getEntity());
            if (res.getStatusLine().getStatusCode() == 200) {
                return new JsonParser().parse(body).getAsJsonObject();
            }
        } catch (Exception ex) {
            throw new IOException(ex.getMessage(), ex);
        }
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

    // Status pretty mode name
    private static String friendlyMode(String gameType, String rawMode) {
        if (!"DUELS".equalsIgnoreCase(gameType)) return (gameType == null || gameType.isEmpty()) ? "Unknown" : gameType;
        if (rawMode == null) return "Duels";
        String r = rawMode.toUpperCase(Locale.ROOT);
        if ("BRIDGE_DUEL".equals(r)) return "Bridge 1v1";
        if ("BRIDGE_DOUBLES".equals(r)) return "Bridge 2v2";
        if ("BRIDGE_THREES".equals(r)) return "Bridge 3v3";
        if ("BRIDGE_FOURS".equals(r)) return "Bridge 4v4";
        if ("BRIDGE_2V2V2V2".equals(r)) return "Bridge 2v2v2v2";
        if ("BRIDGE_3V3V3V3".equals(r)) return "Bridge 3v3v3v3";
        if ("BRIDGE_CTF".equals(r)) return "Bridge CTF";
        return rawMode.replace('_', ' ');
    }

    // Sidebar: Map: <name>
    private static String currentMapFromSidebar() {
        if (mc.theWorld == null) return null;
        Scoreboard sb = mc.theWorld.getScoreboard();
        if (sb == null) return null;
        ScoreObjective obj = sb.getObjectiveInDisplaySlot(1);
        if (obj == null) return null;
        List<Score> scores = new ArrayList<Score>(sb.getSortedScores(obj));
        // high-to-low scorePoints typically mirrors visible order
        Collections.sort(scores, new Comparator<Score>() {
            @Override public int compare(Score a, Score b) {
                return Integer.compare(b.getScorePoints(), a.getScorePoints());
            }
        });
        for (Score sc : scores) {
            String line = EnumChatFormatting.getTextWithoutFormattingCodes(sc.getPlayerName()).trim();
            if (line.toLowerCase(Locale.ROOT).startsWith("map:")) {
                String name = line.substring(4).trim();
                if (name.length() > 0) return name;
            }
        }
        return null;
    }

    // Auto stats: Bridge overall (used on opponents auto-check)
    private static void autoStatCheckBridgeOverall(final String name) {
        EXEC.submit(new Runnable() {
            @Override public void run() {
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
                } catch (Exception ex) {
                    sendPrivate(color("Stats error for " + name + ": " + ex.getMessage(), EnumChatFormatting.RED));
                }
            }
        });
    }

    // Previous opponent same-map detector (at next queue)
    private static void checkPrevOpponentSameMap(final String name) {
        EXEC.submit(new Runnable() {
            @Override public void run() {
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
                        sendPrivate(color(name, EnumChatFormatting.AQUA) + color(" detected on the same map ", EnumChatFormatting.GRAY) + color("(" + map + ")", EnumChatFormatting.GOLD));
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    // Commands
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
            if (a.length == 3 && "set".equalsIgnoreCase(a[0])) {
                try {
                    int mi = Integer.parseInt(a[1]);
                    int ma = Integer.parseInt(a[2]);
                    if (mi < 0 || ma < mi) { sendTo(s, color("Invalid range.", EnumChatFormatting.RED)); return; }
                    minRange = mi; maxRange = ma; saveCfg();
                    sendTo(s, color("Range: ", EnumChatFormatting.GRAY) + color(minRange + "-" + maxRange + "ms", EnumChatFormatting.GOLD));
                } catch (Exception ex) { sendTo(s, color("Usage: /autododge set <min> <max>", EnumChatFormatting.RED)); }
                return;
            }
            if (a.length == 2 && "epsilon".equalsIgnoreCase(a[0])) {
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
            if (a.length == 0 || "help".equalsIgnoreCase(a[0])) {
                sendTo(s, color("BigMod Commands", EnumChatFormatting.AQUA));
                sendTo(s, color("/setapi <key>", EnumChatFormatting.WHITE) + color("  save Hypixel API key", EnumChatFormatting.GRAY));
                sendTo(s, color("/status <player>", EnumChatFormatting.WHITE) + color("  show current mode & map", EnumChatFormatting.GRAY));
                sendTo(s, color("/sc <mode> <player>", EnumChatFormatting.WHITE) + color("  duels/bridge/b, b1/b2/b3/b4/b22/b33", EnumChatFormatting.GRAY));
                sendTo(s, color("/stats, /statscheck", EnumChatFormatting.WHITE) + color("  aliases of /sc", EnumChatFormatting.GRAY));
                sendTo(s, color("/autododge", EnumChatFormatting.WHITE) + color("  toggle; set <min> <max>; epsilon <v>", EnumChatFormatting.GRAY));
                sendTo(s, color("/bigmod compact <on|off>", EnumChatFormatting.WHITE));
                sendTo(s, color("/bigmod logging <on|off>", EnumChatFormatting.WHITE));
                sendTo(s, color("/bigmod version", EnumChatFormatting.WHITE));
                return;
            }
            if (a.length == 1 && "version".equalsIgnoreCase(a[0])) {
                sendTo(s, color("BigMod AutoDodge v" + VERSION, EnumChatFormatting.AQUA)); return;
            }
            if (a.length == 2 && "compact".equalsIgnoreCase(a[0])) {
                compactMode = "on".equalsIgnoreCase(a[1]); saveCfg();
                sendTo(s, color("Compact: ", EnumChatFormatting.GRAY) + color(compactMode ? "ON" : "OFF", EnumChatFormatting.AQUA)); return;
            }
            if (a.length == 2 && "logging".equalsIgnoreCase(a[0])) {
                loggingEnabled = "on".equalsIgnoreCase(a[1]); saveCfg();
                sendTo(s, color("Logging: ", EnumChatFormatting.GRAY) + color(loggingEnabled ? "ON" : "OFF", EnumChatFormatting.AQUA)); return;
            }
        }
        @Override public int getRequiredPermissionLevel() { return 0; }
        @Override public List<String> addTabCompletionOptions(ICommandSender s, String[] a, BlockPos p) {
            if (a.length == 1) return getListOfStringsMatchingLastWord(a, "help", "compact", "logging", "version");
            if (a.length == 2 && ("compact".equalsIgnoreCase(a[0]) || "logging".equalsIgnoreCase(a[0])))
                return getListOfStringsMatchingLastWord(a, "on", "off");
            return Collections.emptyList();
        }
    }

    public static class StatusCmd extends CommandBase {
        @Override public String getCommandName() { return "status"; }
        @Override public String getCommandUsage(ICommandSender s) { return "/status <player>"; }
        @Override public void processCommand(final ICommandSender s, String[] a) {
            if (a.length != 1) { sendTo(s, color("Usage: /status <player>", EnumChatFormatting.RED)); return; }
            final String playerName = a[0];
            EXEC.submit(new Runnable() {
                @Override public void run() {
                    try {
                        String uuid = getUUID(playerName);
                        if (uuid == null) { sendTo(s, color("Player not found.", EnumChatFormatting.RED)); return; }
                        JsonObject root = callAPI("status", Collections.singletonMap("uuid", uuid));
                        if (root == null || !root.has("session")) { sendTo(s, color("No data.", EnumChatFormatting.RED)); return; }
                        JsonObject se = root.getAsJsonObject("session");
                        boolean online = se.has("online") && se.get("online").getAsBoolean();
                        String g = se.has("gameType") ? se.get("gameType").getAsString() : "N/A";
                        String m = se.has("mode") ? se.get("mode").getAsString() : "";
                        String map = se.has("map") ? se.get("map").getAsString() : "N/A";
                        String friendly = friendlyMode(g, m);
                        if (!online) sendTo(s, color(playerName, EnumChatFormatting.AQUA) + color(" is offline", EnumChatFormatting.GRAY));
                        else sendTo(s, color(playerName, EnumChatFormatting.AQUA) + color(" is in ", EnumChatFormatting.GRAY) + color(friendly, EnumChatFormatting.WHITE) +
                                color(" on ", EnumChatFormatting.GRAY) + color(map, EnumChatFormatting.GOLD));
                    } catch (Exception ex) {
                        sendTo(s, color("API error: " + ex.getMessage(), EnumChatFormatting.RED));
                    }
                }
            });
        }
        @Override public int getRequiredPermissionLevel() { return 0; }
    }

    public static class StatsCmd extends CommandBase {
        private final String name;
        public StatsCmd(String n){ this.name = n; }
        @Override public String getCommandName() { return name; }
        @Override public String getCommandUsage(ICommandSender s) { return "/" + name + " <mode> <player>"; }

        @Override public void processCommand(final ICommandSender s, String[] a) {
            if (a.length != 2) { sendTo(s, color("Usage: /" + name + " <mode> <player>", EnumChatFormatting.RED)); return; }

            String modeIn = a[0].toLowerCase(Locale.ROOT).trim();
            final String mode = modeIn.equals("b") ? "bridge" : modeIn; // short alias
            final String player = a[1].trim();

            EXEC.submit(new Runnable() {
                @Override public void run() {
                    try {
                        String uuid = getUUID(player);
                        if (uuid == null) { sendTo(s, color("Player not found.", EnumChatFormatting.RED)); return; }
                        JsonObject root = callAPI("player", Collections.singletonMap("uuid", uuid));
                        if (root == null || !root.has("player")) { sendTo(s, color("No data.", EnumChatFormatting.RED)); return; }
                        JsonObject playerObj = root.getAsJsonObject("player");
                        JsonObject stats = (playerObj != null && playerObj.has("stats") && playerObj.get("stats").isJsonObject())
                                ? playerObj.getAsJsonObject("stats") : null;
                        JsonObject duels = (stats != null && stats.has("Duels") && stats.get("Duels").isJsonObject())
                                ? stats.getAsJsonObject("Duels") : null;
                        if (duels == null) { sendTo(s, color("No Duels stats for " + player, EnumChatFormatting.GRAY)); return; }

                        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.UK);
                        int wins = 0, losses = 0, ws = -1;

                        if ("duels".equals(mode)) {
                            wins = geti(duels, "wins");
                            losses = geti(duels, "losses");
                            ws = firstInt(duels, new String[]{"winstreak", "current_winstreak", "overall_winstreak"});

                        } else if ("bridge".equals(mode)) {
                            for (Map.Entry<String, JsonElement> e : duels.entrySet()) {
                                String k = e.getKey().toLowerCase(Locale.ROOT);
                                if (!e.getValue().isJsonPrimitive()) continue;
                                if (k.contains("bridge") && k.endsWith("_wins"))   wins   += safeInt(e.getValue());
                                if (k.contains("bridge") && k.endsWith("_losses")) losses += safeInt(e.getValue());
                                if (k.contains("bridge") && k.endsWith("_winstreak")) ws = Math.max(ws, safeInt(e.getValue()));
                            }

                        } else if (BRIDGE_MODE_KEYS.containsKey(mode)) {
                            String base = BRIDGE_MODE_KEYS.get(mode);
                            wins   = geti(duels, base + "_wins");
                            losses = geti(duels, base + "_losses");
                            ws     = getiOr(duels, base + "_winstreak", -1);

                        } else {
                            sendTo(s, color("Invalid mode. Try: duels, bridge, b, b1, bridge2, b22, b33...", EnumChatFormatting.RED));
                            return;
                        }

                        double wl = (losses == 0) ? (double) wins : (double) wins / (double) losses;
                        String wsStr = (ws < 0) ? "N/A" : nf.format(ws);
                        String out = color(player, EnumChatFormatting.AQUA) + " " +
                                color("W:", EnumChatFormatting.WHITE) + color(nf.format(wins), EnumChatFormatting.GOLD) + " " +
                                color("L:", EnumChatFormatting.WHITE) + color(nf.format(losses), EnumChatFormatting.GOLD) + " " +
                                color("W/L:", EnumChatFormatting.WHITE) + color(String.format(Locale.UK, "%.2f", wl), EnumChatFormatting.GOLD) + " " +
                                color("Winstreak:", EnumChatFormatting.WHITE) + color(wsStr, EnumChatFormatting.GOLD);
                        sendTo(s, out);
                    } catch (Exception ex) {
                        sendTo(s, color("API error: " + ex.getMessage(), EnumChatFormatting.RED));
                    }
                }
            });
        }

        private int geti(JsonObject o, String k) { return (o.has(k) && o.get(k).isJsonPrimitive()) ? safeInt(o.get(k)) : 0; }
        private int getiOr(JsonObject o, String k, int fallback) { return (o.has(k) && o.get(k).isJsonPrimitive()) ? safeInt(o.get(k)) : fallback; }
        private int firstInt(JsonObject o, String[] keys) {
            for (String k : keys) if (o.has(k) && o.get(k).isJsonPrimitive()) return safeInt(o.get(k));
            return -1;
        }
        @Override public int getRequiredPermissionLevel() { return 0; }
        @Override public List<String> addTabCompletionOptions(ICommandSender s, String[] a, BlockPos p) {
            if (a.length == 1) {
                return getListOfStringsMatchingLastWord(a,
                        "duels","bridge","b",
                        "b1","bridge1","b2","bridge2","b3","bridge3","b4","bridge4",
                        "b22","bridge22","b33","bridge33");
            }
            return Collections.emptyList();
        }
    }

    // Utils
    private static int safeInt(JsonElement e) {
        try { return e.getAsInt(); } catch (Exception ex) { return 0; }
    }
    private static String joinList(Collection<String> names) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String n : names) { if (!first) sb.append(", "); first = false; sb.append(n); }
        return sb.toString();
    }
}
