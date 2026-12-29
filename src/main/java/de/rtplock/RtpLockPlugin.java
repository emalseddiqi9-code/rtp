package de.rtplock;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.World.Environment;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RtpLockPlugin extends JavaPlugin implements TabExecutor {

    /** Dauerhafte Sperre (kein Timer). */
    private static final long PERMANENT = Long.MAX_VALUE;
    private static final Pattern DURATION_PART = Pattern.compile("(\\d+)([dhms])", Pattern.CASE_INSENSITIVE);
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private static final Set<Material> UNSAFE = EnumSet.of(
            Material.LAVA, Material.WATER, Material.FIRE, Material.SOUL_FIRE, Material.CACTUS,
            Material.MAGMA_BLOCK, Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.POWDER_SNOW,
            Material.SWEET_BERRY_BUSH, Material.WITHER_ROSE, Material.BEDROCK, Material.COBWEB,
            Material.END_PORTAL, Material.NETHER_PORTAL, Material.END_GATEWAY
    );

    public enum Dim {
        WORLD("Overworld", Environment.NORMAL, "world", "overworld"),
        NETHER("Nether", Environment.NETHER, "nether"),
        END("End", Environment.THE_END, "end", "the_end");

        final String display;
        final Environment env;
        final String[] names;

        Dim(String display, Environment env, String... names) {
            this.display = display;
            this.env = env;
            this.names = names;
        }

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Dim parse(String s) {
            String in = s.toLowerCase(Locale.ROOT);
            for (Dim d : values()) {
                for (String n : d.names) {
                    if (n.equals(in)) return d;
                }
            }
            return null;
        }
    }

    private final Map<Dim, Long> locks = new EnumMap<>(Dim.class);
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Set<UUID> busy = new HashSet<>();
    private File dataFile;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        loadData();

        var cmd = getCommand("rtp");
        if (cmd == null) {
            getLogger().severe("Befehl 'rtp' fehlt in der plugin.yml. Plugin wird deaktiviert.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        cmd.setExecutor(this);
        cmd.setTabCompleter(this);

        // Jede Sekunde prüfen, ob ein Timer abgelaufen ist.
        Bukkit.getScheduler().runTaskTimer(this, this::tickLocks, 20L, 20L);
    }

    @Override
    public void onDisable() {
        saveData();
    }

    // ------------------------------------------------------------------ persistence

    private void loadData() {
        locks.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(dataFile);
        for (Dim d : Dim.values()) {
            if (!yml.contains("locks." + d.key())) continue;
            long v = yml.getLong("locks." + d.key(), -1L);
            locks.put(d, v < 0 ? PERMANENT : v);
        }
    }

    private void saveData() {
        YamlConfiguration yml = new YamlConfiguration();
        for (Map.Entry<Dim, Long> e : locks.entrySet()) {
            yml.set("locks." + e.getKey().key(), e.getValue() == PERMANENT ? -1L : e.getValue());
        }
        try {
            if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
                getLogger().warning("Datenordner konnte nicht erstellt werden.");
            }
            yml.save(dataFile);
        } catch (IOException ex) {
            getLogger().severe("data.yml konnte nicht gespeichert werden: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ lock logic

    private boolean isLocked(Dim d) {
        Long until = locks.get(d);
        if (until == null) return false;
        return until == PERMANENT || until > System.currentTimeMillis();
    }

    /** Verbleibende Millisekunden, -1 bei dauerhafter Sperre. */
    private long remainingMillis(Dim d) {
        Long until = locks.get(d);
        if (until == null || until == PERMANENT) return -1L;
        return Math.max(0L, until - System.currentTimeMillis());
    }

    private void tickLocks() {
        boolean changed = false;
        long now = System.currentTimeMillis();
        for (Dim d : Dim.values()) {
            Long until = locks.get(d);
            if (until != null && until != PERMANENT && until <= now) {
                locks.remove(d);
                changed = true;
                Bukkit.broadcast(msg("broadcast-unlocked", "%dim%", d.display));
            }
        }
        if (changed) saveData();
    }

    private Component lockedMessage(Dim d) {
        long rem = remainingMillis(d);
        if (rem < 0) return msg("locked", "%dim%", d.display);
        return msg("locked-timer", "%dim%", d.display, "%time%", formatDuration(rem));
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length == 0) {
            sendStatus(sender);
            if (sender.hasPermission("rtplock.admin")) {
                sender.sendMessage(msg("usage-admin"));
            }
            return true;
        }

        String first = args[0].toLowerCase(Locale.ROOT);

        if (first.equals("reload")) {
            if (!sender.hasPermission("rtplock.admin")) {
                sender.sendMessage(msg("no-permission"));
                return true;
            }
            reloadConfig();
            sender.sendMessage(msg("reloaded"));
            return true;
        }

        // /rtp time <dim> <zeit>
        if (first.equals("time")) {
            if (!requireAdmin(sender)) return true;
            if (args.length < 3) {
                sender.sendMessage(msg("usage-admin"));
                return true;
            }
            Dim d = Dim.parse(args[1]);
            if (d == null) {
                sender.sendMessage(msg("unknown-dimension"));
                return true;
            }
            handleTime(sender, d, args[2]);
            return true;
        }

        Dim dim = Dim.parse(first);
        if (dim == null) {
            sender.sendMessage(msg("unknown-dimension"));
            return true;
        }

        if (args.length >= 2) {
            if (!requireAdmin(sender)) return true;
            switch (args[1].toLowerCase(Locale.ROOT)) {
                case "lock" -> handleLock(sender, dim);
                case "unlock" -> handleUnlock(sender, dim);
                case "time" -> {
                    if (args.length < 3) {
                        sender.sendMessage(msg("usage-admin"));
                    } else {
                        handleTime(sender, dim, args[2]);
                    }
                }
                default -> sender.sendMessage(msg("usage-admin"));
            }
            return true;
        }

        // /rtp <dim>
        if (!(sender instanceof Player player)) {
            sender.sendMessage(msg("players-only"));
            return true;
        }
        if (!player.hasPermission("rtplock.use")) {
            player.sendMessage(msg("no-permission"));
            return true;
        }
        if (isLocked(dim) && !player.hasPermission("rtplock.bypass.lock")) {
            player.sendMessage(lockedMessage(dim));
            return true;
        }
        if (busy.contains(player.getUniqueId())) {
            player.sendMessage(msg("already-running"));
            return true;
        }
        if (!player.hasPermission("rtplock.bypass.cooldown")) {
            Long last = cooldowns.get(player.getUniqueId());
            long cd = getConfig().getLong("settings.cooldown-seconds", 30) * 1000L;
            if (last != null && last + cd > System.currentTimeMillis()) {
                player.sendMessage(msg("cooldown", "%time%", formatDuration(last + cd - System.currentTimeMillis())));
                return true;
            }
        }
        startRtp(player, dim);
        return true;
    }

    private boolean requireAdmin(CommandSender sender) {
        if (sender.hasPermission("rtplock.admin")) return true;
        sender.sendMessage(msg("no-permission"));
        return false;
    }

    private void handleLock(CommandSender sender, Dim d) {
        locks.put(d, PERMANENT);
        saveData();
        sender.sendMessage(msg("now-locked", "%dim%", d.display));
        Bukkit.broadcast(msg("broadcast-locked", "%dim%", d.display));
    }

    private void handleUnlock(CommandSender sender, Dim d) {
        if (locks.remove(d) == null) {
            sender.sendMessage(msg("already-unlocked", "%dim%", d.display));
            return;
        }
        saveData();
        sender.sendMessage(msg("now-unlocked", "%dim%", d.display));
        Bukkit.broadcast(msg("broadcast-unlocked", "%dim%", d.display));
    }

    private void handleTime(CommandSender sender, Dim d, String input) {
        long millis = parseDuration(input);
        if (millis <= 0) {
            sender.sendMessage(msg("invalid-time"));
            return;
        }
        locks.put(d, System.currentTimeMillis() + millis);
        saveData();
        String time = formatDuration(millis);
        sender.sendMessage(msg("now-locked-timer", "%dim%", d.display, "%time%", time));
        Bukkit.broadcast(msg("broadcast-locked-timer", "%dim%", d.display, "%time%", time));
    }

    private void sendStatus(CommandSender sender) {
        sender.sendMessage(msg("status-header"));
        for (Dim d : Dim.values()) {
            if (!isLocked(d)) {
                sender.sendMessage(msg("status-open", "%dim%", d.display));
                continue;
            }
            long rem = remainingMillis(d);
            if (rem < 0) {
                sender.sendMessage(msg("status-locked", "%dim%", d.display));
            } else {
                sender.sendMessage(msg("status-locked-timer", "%dim%", d.display, "%time%", formatDuration(rem)));
            }
        }
        sender.sendMessage(msg("usage"));
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String alias, @NotNull String[] args) {
        boolean admin = sender.hasPermission("rtplock.admin");
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            out.addAll(List.of("world", "nether", "end"));
            if (admin) out.addAll(List.of("time", "reload"));
        } else if (args.length == 2 && admin) {
            if (args[0].equalsIgnoreCase("time")) {
                out.addAll(List.of("world", "nether", "end"));
            } else if (Dim.parse(args[0]) != null) {
                out.addAll(List.of("lock", "unlock", "time"));
            }
        } else if (args.length == 3 && admin) {
            boolean timeCmd = args[0].equalsIgnoreCase("time")
                    || (Dim.parse(args[0]) != null && args[1].equalsIgnoreCase("time"));
            if (timeCmd) out.addAll(List.of("30m", "1h", "6h", "1d"));
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(s -> !s.toLowerCase(Locale.ROOT).startsWith(prefix));
        return out.isEmpty() ? Collections.emptyList() : out;
    }

    // ------------------------------------------------------------------ random teleport

    private World findWorld(Dim d) {
        String configured = getConfig().getString("worlds." + d.key(), "");
        if (configured != null && !configured.isBlank()) {
            World w = Bukkit.getWorld(configured);
            if (w != null) return w;
        }
        for (World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() == d.env) return w;
        }
        return null;
    }

    private void startRtp(Player player, Dim dim) {
        World world = findWorld(dim);
        if (world == null) {
            player.sendMessage(msg("world-missing", "%dim%", dim.display));
            return;
        }
        busy.add(player.getUniqueId());
        player.sendMessage(msg("teleporting", "%dim%", dim.display));
        attempt(player, world, dim, 0);
    }

    private void finish(Player player) {
        busy.remove(player.getUniqueId());
    }

    private void attempt(Player player, World world, Dim dim, int tries) {
        if (!player.isOnline()) {
            finish(player);
            return;
        }
        if (tries >= Math.max(1, getConfig().getInt("settings.max-attempts", 40))) {
            player.sendMessage(msg("failed"));
            finish(player);
            return;
        }

        int[] xz = randomXZ(dim);
        world.getChunkAtAsync(xz[0] >> 4, xz[1] >> 4).whenComplete((chunk, err) ->
                Bukkit.getScheduler().runTask(this, () -> {
                    if (!player.isOnline()) {
                        finish(player);
                        return;
                    }
                    if (err != null || chunk == null) {
                        attempt(player, world, dim, tries + 1);
                        return;
                    }
                    // Zwischenzeitlich gesperrt?
                    if (isLocked(dim) && !player.hasPermission("rtplock.bypass.lock")) {
                        player.sendMessage(lockedMessage(dim));
                        finish(player);
                        return;
                    }
                    Location loc = findSafe(world, dim, xz[0], xz[1]);
                    if (loc == null) {
                        attempt(player, world, dim, tries + 1);
                        return;
                    }
                    player.teleportAsync(loc).whenComplete((ok, tpErr) ->
                            Bukkit.getScheduler().runTask(this, () -> {
                                finish(player);
                                if (tpErr != null || ok == null || !ok) {
                                    player.sendMessage(msg("failed"));
                                    return;
                                }
                                cooldowns.put(player.getUniqueId(), System.currentTimeMillis());
                                player.sendMessage(msg("teleported",
                                        "%dim%", dim.display,
                                        "%x%", String.valueOf(loc.getBlockX()),
                                        "%y%", String.valueOf(loc.getBlockY()),
                                        "%z%", String.valueOf(loc.getBlockZ())));
                            }));
                }));
    }

    private int[] randomXZ(Dim dim) {
        String p = "radius." + dim.key() + ".";
        double min = Math.max(0, getConfig().getDouble(p + "min", 100));
        double max = Math.max(min + 1, getConfig().getDouble(p + "max", 1000));
        int cx = getConfig().getInt(p + "center-x", 0);
        int cz = getConfig().getInt(p + "center-z", 0);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double angle = r.nextDouble(0, Math.PI * 2);
        // gleichmäßig verteilt über die Kreisringfläche
        double radius = Math.sqrt(r.nextDouble() * (max * max - min * min) + min * min);
        return new int[]{cx + (int) Math.round(Math.cos(angle) * radius),
                cz + (int) Math.round(Math.sin(angle) * radius)};
    }

    private Location findSafe(World world, Dim dim, int x, int z) {
        if (!world.getWorldBorder().isInside(new Location(world, x, 64, z))) return null;

        if (dim == Dim.NETHER) {
            int top = Math.min(world.getMaxHeight() - 1, 120);
            for (int y = top; y > Math.max(world.getMinHeight() + 2, 32); y--) {
                Block feet = world.getBlockAt(x, y, z);
                Block head = world.getBlockAt(x, y + 1, z);
                Block below = world.getBlockAt(x, y - 1, z);
                if (feet.isEmpty() && head.isEmpty() && isSolidSafe(below)) {
                    return new Location(world, x + 0.5, y, z + 0.5);
                }
            }
            return null;
        }

        int y = world.getHighestBlockYAt(x, z);
        Block ground = world.getBlockAt(x, y, z);
        if (ground.isEmpty() || !isSolidSafe(ground)) return null;
        Block feet = world.getBlockAt(x, y + 1, z);
        Block head = world.getBlockAt(x, y + 2, z);
        if (!feet.isEmpty() && !feet.isPassable()) return null;
        if (!head.isEmpty() && !head.isPassable()) return null;
        if (UNSAFE.contains(feet.getType()) || UNSAFE.contains(head.getType())) return null;
        return new Location(world, x + 0.5, y + 1, z + 0.5);
    }

    private boolean isSolidSafe(Block b) {
        return b.getType().isSolid() && !UNSAFE.contains(b.getType()) && !b.isLiquid();
    }

    // ------------------------------------------------------------------ helpers

    private Component msg(String key, String... replacements) {
        String prefix = getConfig().getString("messages.prefix", "");
        String raw = getConfig().getString("messages." + key, "<red>Nachricht fehlt: " + key);
        // Nur Werte ersetzen (keine Nutzer-Eingaben im MiniMessage-Parser): Werte sind intern erzeugt.
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            raw = raw.replace(replacements[i], replacements[i + 1]);
        }
        return MM.deserialize(prefix + raw);
    }

    /** Parst z. B. 30m, 2h, 1d12h, 1h30m15s. Eine reine Zahl zählt als Minuten. Gibt -1 bei Fehler zurück. */
    static long parseDuration(String input) {
        if (input == null || input.isBlank()) return -1;
        String s = input.trim();
        if (s.chars().allMatch(Character::isDigit)) {
            try {
                return Math.multiplyExact(Long.parseLong(s), 60_000L);
            } catch (NumberFormatException | ArithmeticException e) {
                return -1;
            }
        }
        Matcher m = DURATION_PART.matcher(s);
        long total = 0;
        int consumed = 0;
        try {
            while (m.find()) {
                if (m.start() != consumed) return -1;
                consumed = m.end();
                long n = Long.parseLong(m.group(1));
                long unit = switch (Character.toLowerCase(m.group(2).charAt(0))) {
                    case 'd' -> 86_400_000L;
                    case 'h' -> 3_600_000L;
                    case 'm' -> 60_000L;
                    default -> 1_000L;
                };
                total = Math.addExact(total, Math.multiplyExact(n, unit));
            }
        } catch (NumberFormatException | ArithmeticException e) {
            return -1;
        }
        return consumed == s.length() ? total : -1;
    }

    static String formatDuration(long millis) {
        long totalSeconds = (millis + 999) / 1000;
        long d = totalSeconds / 86400;
        long h = (totalSeconds % 86400) / 3600;
        long m = (totalSeconds % 3600) / 60;
        long s = totalSeconds % 60;
        StringBuilder sb = new StringBuilder();
        if (d > 0) sb.append(d).append("d ");
        if (h > 0 || d > 0) sb.append(h).append("h ");
        if (m > 0 || h > 0 || d > 0) sb.append(m).append("m ");
        sb.append(s).append("s");
        return sb.toString().trim();
    }
}
