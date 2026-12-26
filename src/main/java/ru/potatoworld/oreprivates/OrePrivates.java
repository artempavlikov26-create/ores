package ru.potatoworld.oreprivates;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Directional;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.projectiles.ProjectileSource;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public final class OrePrivates extends JavaPlugin implements Listener {

    private static final class Claim {
        String world;
        int x, y, z, size;
        UUID owner;
        final Set<UUID> members = new HashSet<>();

        int min(int c) { return c - size / 2; }
        int max(int c) { return min(c) + size - 1; }

        boolean contains(Block b) {
            return b.getWorld().getName().equals(world)
                    && b.getX() >= min(x) && b.getX() <= max(x)
                    && b.getY() >= min(y) && b.getY() <= max(y)
                    && b.getZ() >= min(z) && b.getZ() <= max(z);
        }

        boolean intersects(Claim o) {
            return world.equals(o.world)
                    && min(x) <= o.max(o.x) && max(x) >= o.min(o.x)
                    && min(y) <= o.max(o.y) && max(y) >= o.min(o.y)
                    && min(z) <= o.max(o.z) && max(z) >= o.min(o.z);
        }

        boolean allowed(UUID id) { return owner.equals(id) || members.contains(id); }
        String key() { return key(world, x, y, z); }
        static String key(String w, int x, int y, int z) { return w + ";" + x + ";" + y + ";" + z; }
        static String key(Block b) { return key(b.getWorld().getName(), b.getX(), b.getY(), b.getZ()); }
    }

    private final Map<String, Claim> claims = new HashMap<>();
    /** Обсидиан: {сколько взрывов получил, сколько нужно}. Сбрасывается при рестарте. */
    private final Map<String, int[]> obsidianHits = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        load();
        waterKey = new NamespacedKey(this, "water_tnt");
        ShapelessRecipe recipe = new ShapelessRecipe(waterKey, waterTnt(1));
        recipe.addIngredient(Material.TNT);
        recipe.addIngredient(Material.WATER_BUCKET);
        getServer().addRecipe(recipe);
        getServer().getPluginManager().registerEvents(this, this);
    }

    // ---------- водяной ТНТ ----------

    private NamespacedKey waterKey;
    private boolean dispensingWaterTnt;

    private ItemStack waterTnt(int amount) {
        ItemStack item = new ItemStack(Material.TNT, amount);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("Водяной ТНТ", NamedTextColor.AQUA));
        meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(waterKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isWaterTnt(ItemStack item) {
        return item.hasItemMeta() && item.getItemMeta().getPersistentDataContainer().has(waterKey);
    }

    private void mark(TNTPrimed tnt) {
        tnt.getPersistentDataContainer().set(waterKey, PersistentDataType.BYTE, (byte) 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWaterDispense(BlockDispenseEvent e) {
        if (!isWaterTnt(e.getItem())) return;
        // раздатчик создаёт TNTPrimed сразу после этого события
        dispensingWaterTnt = true;
        getServer().getScheduler().runTask(this, () -> dispensingWaterTnt = false);
    }

    @EventHandler
    public void onSpawn(EntitySpawnEvent e) {
        if (dispensingWaterTnt && e.getEntity() instanceof TNTPrimed tnt) {
            dispensingWaterTnt = false;
            mark(tnt);
        }
    }

    /** Взрыв пробивает воду: добавляет блоки вокруг в список разрушаемых. */
    private void blastThroughWater(Block center, List<Block> list) {
        int r = getConfig().getInt("water-tnt.radius", 4);
        Set<Block> found = new HashSet<>(list);
        for (int x = -r; x <= r; x++) {
            for (int y = -r; y <= r; y++) {
                for (int z = -r; z <= r; z++) {
                    if (x * x + y * y + z * z > r * r) continue;
                    Block b = center.getRelative(x, y, z);
                    // прочные блоки (обсидиан, бедрок и т.п.) не трогаем
                    if (b.getType().isAir() || b.isLiquid() || b.getType().getBlastResistance() >= 600) continue;
                    if (found.add(b)) list.add(b);
                }
            }
        }
    }

    // ---------- хранение ----------

    private void load() {
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(new File(getDataFolder(), "claims.yml"));
        ConfigurationSection root = yml.getConfigurationSection("claims");
        if (root == null) return;
        for (String id : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(id);
            Claim c = new Claim();
            c.world = s.getString("world");
            c.x = s.getInt("x");
            c.y = s.getInt("y");
            c.z = s.getInt("z");
            c.size = s.getInt("size");
            c.owner = UUID.fromString(s.getString("owner"));
            s.getStringList("members").forEach(m -> c.members.add(UUID.fromString(m)));
            claims.put(c.key(), c);
        }
    }

    private void save() {
        YamlConfiguration yml = new YamlConfiguration();
        int i = 0;
        for (Claim c : claims.values()) {
            String p = "claims." + (i++) + ".";
            yml.set(p + "world", c.world);
            yml.set(p + "x", c.x);
            yml.set(p + "y", c.y);
            yml.set(p + "z", c.z);
            yml.set(p + "size", c.size);
            yml.set(p + "owner", c.owner.toString());
            yml.set(p + "members", c.members.stream().map(UUID::toString).toList());
        }
        try {
            yml.save(new File(getDataFolder(), "claims.yml"));
        } catch (IOException e) {
            getLogger().severe("Не удалось сохранить claims.yml: " + e.getMessage());
        }
    }

    // ---------- вспомогательное ----------

    private static int sizeOf(Material m) {
        return switch (m) {
            case GOLD_ORE, DEEPSLATE_GOLD_ORE -> 5;
            case DIAMOND_ORE, DEEPSLATE_DIAMOND_ORE -> 10;
            case EMERALD_ORE, DEEPSLATE_EMERALD_ORE -> 15;
            default -> 0;
        };
    }

    /** true, если в этом месте есть чужой приват. */
    private boolean denied(Block b, Player p) {
        if (p.hasPermission("oreprivates.admin")) return false;
        for (Claim c : claims.values()) {
            if (c.contains(b) && !c.allowed(p.getUniqueId())) return true;
        }
        return false;
    }

    private boolean inClaim(Block b) {
        return claims.values().stream().anyMatch(c -> c.contains(b));
    }

    /** true, если что-то из from попадает в приват, которому from не принадлежит. */
    private boolean entersClaim(Block from, Block to) {
        return claims.values().stream().anyMatch(c -> c.contains(to) && !c.contains(from));
    }

    private static void msg(CommandSender s, String text, NamedTextColor color) {
        s.sendMessage(Component.text(text, color));
    }

    private void warn(Player p) {
        p.sendActionBar(Component.text("Это чужой приват!", NamedTextColor.RED));
    }

    // ---------- создание и ломание ----------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        Player p = e.getPlayer();
        Block b = e.getBlockPlaced();
        boolean foreign = denied(b, p);
        if (e instanceof BlockMultiPlaceEvent multi) {
            for (BlockState st : multi.getReplacedBlockStates()) foreign |= denied(st.getBlock(), p);
        }
        if (foreign) {
            e.setCancelled(true);
            warn(p);
            return;
        }

        if (isWaterTnt(e.getItemInHand())) {
            // водяной ТНТ поджигается сразу при установке
            e.setCancelled(true);
            var hand = e.getHand();
            var location = b.getLocation().add(0.5, 0, 0.5);
            getServer().getScheduler().runTask(this, () -> {
                ItemStack stack = p.getInventory().getItem(hand);
                if (stack == null || !isWaterTnt(stack)) return;
                if (p.getGameMode() != GameMode.CREATIVE) stack.subtract();
                location.getWorld().spawn(location, TNTPrimed.class, t -> {
                    mark(t);
                    t.setSource(p);
                    t.setFuseTicks(80);
                });
            });
            return;
        }

        obsidianHits.remove(Claim.key(b));
        int size = sizeOf(b.getType());
        if (size == 0) return;

        Claim c = new Claim();
        c.world = b.getWorld().getName();
        c.x = b.getX();
        c.y = b.getY();
        c.z = b.getZ();
        c.size = size;
        c.owner = p.getUniqueId();

        for (Claim other : claims.values()) {
            if (!other.owner.equals(c.owner) && c.intersects(other)) {
                e.setCancelled(true);
                msg(p, "Приват пересекается с чужим.", NamedTextColor.RED);
                return;
            }
        }
        claims.put(c.key(), c);
        save();
        msg(p, "Приват " + size + "x" + size + "x" + size + " создан.", NamedTextColor.GREEN);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (denied(e.getBlock(), e.getPlayer())) {
            e.setCancelled(true);
            warn(e.getPlayer());
            return;
        }
        obsidianHits.remove(Claim.key(e.getBlock()));
        if (claims.remove(Claim.key(e.getBlock())) != null) {
            save();
            msg(e.getPlayer(), "Приват удалён.", NamedTextColor.YELLOW);
        }
    }

    // ---------- взрывы ----------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        boolean tnt = e.getEntity() instanceof TNTPrimed
                || e.getEntity() instanceof org.bukkit.entity.minecart.ExplosiveMinecart;
        if (!tnt && getConfig().getBoolean("only-tnt-explosions")) e.blockList().removeIf(this::inClaim);
        if (e.getEntity().getPersistentDataContainer().has(waterKey)) {
            blastThroughWater(e.getLocation().getBlock(), e.blockList());
        }
        removeExploded(e.blockList());
        if (tnt) damageObsidian(e.getLocation().getBlock());
    }

    private void damageObsidian(Block center) {
        int r = getConfig().getInt("obsidian.radius", 4);
        int min = Math.max(1, getConfig().getInt("obsidian.min-tnt", 3));
        int max = Math.max(min, getConfig().getInt("obsidian.max-tnt", 7));
        for (int x = -r; x <= r; x++) {
            for (int y = -r; y <= r; y++) {
                for (int z = -r; z <= r; z++) {
                    if (x * x + y * y + z * z > r * r) continue;
                    Block b = center.getRelative(x, y, z);
                    if (b.getType() != Material.OBSIDIAN && b.getType() != Material.CRYING_OBSIDIAN) continue;
                    String key = Claim.key(b);
                    int[] hit = obsidianHits.computeIfAbsent(key,
                            k -> new int[]{0, ThreadLocalRandom.current().nextInt(min, max + 1)});
                    if (++hit[0] >= hit[1]) {
                        obsidianHits.remove(key);
                        b.setType(Material.AIR);
                    }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        if (getConfig().getBoolean("only-tnt-explosions")) e.blockList().removeIf(this::inClaim);
        removeExploded(e.blockList());
    }

    private void removeExploded(List<Block> blocks) {
        boolean changed = false;
        for (Block b : blocks) {
            Claim c = claims.remove(Claim.key(b));
            if (c == null) continue;
            changed = true;
            Player owner = Bukkit.getPlayer(c.owner);
            if (owner != null) {
                msg(owner, "Ваш приват на " + c.x + " " + c.y + " " + c.z + " взорван!", NamedTextColor.RED);
            }
        }
        if (changed) save();
    }

    // ---------- защита от чужих ----------

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        Block b = e.getClickedBlock();
        if (b == null || !denied(b, e.getPlayer())) return;

        if (e.getAction() == Action.PHYSICAL) {
            e.setCancelled(true);
            return;
        }
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK) return;

        e.setUseInteractedBlock(Event.Result.DENY);
        e.setUseItemInHand(Event.Result.DENY);
        warn(e.getPlayer());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        if (denied(e.getBlock(), e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent e) {
        if (denied(e.getBlock(), e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onIgnite(BlockIgniteEvent e) {
        if (e.getPlayer() != null) {
            if (denied(e.getBlock(), e.getPlayer())) e.setCancelled(true);
        } else if (inClaim(e.getBlock())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) {
        if (inClaim(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onFlow(BlockFromToEvent e) {
        if (entersClaim(e.getBlock(), e.getToBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDispense(BlockDispenseEvent e) {
        Material m = e.getItem().getType();
        if (m == Material.TNT) return;
        if (e.getBlock().getBlockData() instanceof Directional d
                && entersClaim(e.getBlock(), e.getBlock().getRelative(d.getFacing()))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        if (pistonBlocked(e.getBlock(), e.getBlocks(), e.getDirection())
                || entersClaim(e.getBlock(), e.getBlock().getRelative(e.getDirection()))) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        if (pistonBlocked(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true);
    }

    private boolean pistonBlocked(Block piston, List<Block> moved, BlockFace dir) {
        for (Block b : moved) {
            if (claims.containsKey(Claim.key(b))) return true;
            if (entersClaim(piston, b) || entersClaim(piston, b.getRelative(dir))) return true;
        }
        return false;
    }

    @EventHandler(ignoreCancelled = true)
    public void onMobGrief(EntityChangeBlockEvent e) {
        Entity en = e.getEntity();
        if ((en instanceof Enderman || en instanceof Wither || en instanceof Ravager)
                && inClaim(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent e) {
        Block from = blockOf(e.getSource());
        Block to = blockOf(e.getDestination());
        // вытаскивать предметы из привата наружу нельзя
        if (from != null && to != null && entersClaim(to, from)) e.setCancelled(true);
    }

    private static Block blockOf(Inventory inv) {
        return inv.getLocation() == null ? null : inv.getLocation().getBlock();
    }

    @EventHandler(ignoreCancelled = true)
    public void onHangingPlace(HangingPlaceEvent e) {
        if (e.getPlayer() != null && denied(e.getEntity().getLocation().getBlock(), e.getPlayer())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onHangingBreak(HangingBreakByEntityEvent e) {
        Player p = attacker(e.getRemover());
        if (p != null && denied(e.getEntity().getLocation().getBlock(), p)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityDamage(EntityDamageByEntityEvent e) {
        // игроков и враждебных мобов бить можно, остальное в чужом привате нельзя
        if (e.getEntity() instanceof Player || e.getEntity() instanceof Monster) return;
        Player p = attacker(e.getDamager());
        if (p != null && denied(e.getEntity().getLocation().getBlock(), p)) e.setCancelled(true);
    }

    private static Player attacker(Entity en) {
        if (en instanceof Player p) return p;
        if (en instanceof Projectile pr) {
            ProjectileSource src = pr.getShooter();
            if (src instanceof Player p) return p;
        }
        return null;
    }

    @EventHandler(ignoreCancelled = true)
    public void onArmorStand(PlayerArmorStandManipulateEvent e) {
        if (denied(e.getRightClicked().getLocation().getBlock(), e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onUseEntity(PlayerInteractEntityEvent e) {
        Entity en = e.getRightClicked();
        if (!(en instanceof Player) && denied(en.getLocation().getBlock(), e.getPlayer())) e.setCancelled(true);
    }

    // ---------- команда ----------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p) || args.length == 0) return false;
        Block at = p.getLocation().getBlock();
        List<Claim> here = claims.values().stream().filter(c -> c.contains(at)).toList();

        if (args[0].equalsIgnoreCase("info")) {
            if (here.isEmpty()) msg(p, "Здесь нет привата.", NamedTextColor.GRAY);
            for (Claim c : here) {
                String name = Bukkit.getOfflinePlayer(c.owner).getName();
                msg(p, "Приват " + c.size + "x" + c.size + "x" + c.size + ", владелец: " + name,
                        NamedTextColor.AQUA);
            }
            return true;
        }

        if (args[0].equalsIgnoreCase("tnt") && p.hasPermission("oreprivates.admin")) {
            p.getInventory().addItem(waterTnt(16));
            return true;
        }

        boolean add = args[0].equalsIgnoreCase("add");
        if (args.length < 2 || (!add && !args[0].equalsIgnoreCase("remove"))) return false;

        OfflinePlayer target = Bukkit.getOfflinePlayerIfCached(args[1]);
        if (target == null) {
            msg(p, "Этот игрок ещё не заходил на сервер.", NamedTextColor.RED);
            return true;
        }
        int count = 0;
        for (Claim c : here) {
            if (!c.owner.equals(p.getUniqueId())) continue;
            if (add) c.members.add(target.getUniqueId());
            else c.members.remove(target.getUniqueId());
            count++;
        }
        if (count == 0) {
            msg(p, "Встаньте внутри своего привата.", NamedTextColor.RED);
            return true;
        }
        save();
        msg(p, (add ? "Добавлен: " : "Удалён: ") + args[1], NamedTextColor.GREEN);
        return true;
    }
}
