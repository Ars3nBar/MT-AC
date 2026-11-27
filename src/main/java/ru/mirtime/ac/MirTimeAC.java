package ru.mirtime.ac;

import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MirTimeAC extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {

    public static class NeuralProfile {
        public int riskScore = 0;
        public final Map<String, Integer> checkHits = new HashMap<>();
        public final List<Long> clickTimestamps = new ArrayList<>();
        public int airTicks = 0;
        public int packetsThisSec = 0;
        public long lastHitTime = 0;
        public UUID lastHitTarget = null;
        public float lastYaw = 0;
        public long lastInvClickTime = 0;
        public int fastInvStreak = 0;
        public int diamondVeinsFound = 0;
        public long veinWindowStart = System.currentTimeMillis();
        public Location lastSafeLoc = null;
        public long lastAlertTime = 0;
    }

    public static class PendingBan {
        public final UUID uuid;
        public final String playerName;
        public final String topCheck;
        public final String article;
        public final String duration;
        public final String reason;
        public final long executeAt;

        public PendingBan(UUID uuid, String playerName, String topCheck, String article, String duration, String reason, long executeAt) {
            this.uuid = uuid;
            this.playerName = playerName;
            this.topCheck = topCheck;
            this.article = article;
            this.duration = duration;
            this.reason = reason;
            this.executeAt = executeAt;
        }
    }

    private final Map<UUID, NeuralProfile> profiles = new ConcurrentHashMap<>();
    private final Map<UUID, PendingBan> pendingBans = new ConcurrentHashMap<>();
    private NamespacedKey mtItemKey;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        mtItemKey = new NamespacedKey("mirtimeitems", "mt_item_id");
        if (getCommand("mtac") != null) {
            getCommand("mtac").setExecutor(this);
            getCommand("mtac").setTabCompleter(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);

        // 1. Секундный нейро-анализ CPS, энтропии кликов и пакетов
        new BukkitRunnable() {
            @Override
            public void run() {
                int maxCps = getConfig().getInt("checks.autoclicker.max-cps", 19);
                double minStd = getConfig().getDouble("checks.autoclicker.min-interval-stddev-ms", 3.2);

                for (Map.Entry<UUID, NeuralProfile> entry : profiles.entrySet()) {
                    Player p = Bukkit.getPlayer(entry.getKey());
                    NeuralProfile np = entry.getValue();
                    if (p == null || isExempt(p)) {
                        np.clickTimestamps.clear();
                        np.packetsThisSec = 0;
                        continue;
                    }

                    // Анализ CPS и равномерности интервалов (AI Entropy)
                    if (getConfig().getBoolean("checks.autoclicker.enabled", true)) {
                        int cps = np.clickTimestamps.size();
                        if (cps > maxCps) {
                            feedNeural(p, "AutoClicker", "Высокий CPS: " + cps, 18, false);
                        } else if (cps >= 13) {
                            double stdDev = calcIntervalStdDev(np.clickTimestamps);
                            if (stdDev < minStd) {
                                feedNeural(p, "AutoClicker", String.format(Locale.US, "Робот-кликер (разброс %.1f мс, %d CPS)", stdDev, cps), 22, false);
                            }
                        }
                    }
                    np.clickTimestamps.clear();

                    // Анализ Timer
                    if (np.packetsThisSec > 28) {
                        feedNeural(p, "Timer", "Аномалия тиков: " + np.packetsThisSec + " пак/с", 15, true);
                    }
                    np.packetsThisSec = 0;
                }
            }
        }.runTaskTimer(this, 20L, 20L);

        // 2. Плавное снижение риска для честных игроков каждые 20 сек + проверка очереди 1-часовых банов
        new BukkitRunnable() {
            @Override
            public void run() {
                for (NeuralProfile np : profiles.values()) {
                    np.riskScore = Math.max(0, np.riskScore - 3);
                }

                long now = System.currentTimeMillis();
                boolean reqOnline = getConfig().getBoolean("ai-punishment.require-online", true);

                Iterator<Map.Entry<UUID, PendingBan>> it = pendingBans.entrySet().iterator();
                while (it.hasNext()) {
                    PendingBan pb = it.next().getValue();
                    if (now < pb.executeAt) continue;

                    Player target = Bukkit.getPlayer(pb.uuid);
                    if (reqOnline && (target == null || !target.isOnline())) {
                        continue; // Ждём пока зайдёт в сеть
                    }

                    it.remove();
                    executeDelayedBan(pb);
                }
            }
        }.runTaskTimer(this, 100L, 100L);

        Bukkit.getConsoleSender().sendMessage(color("&#0055ff&l[MT-AI] &8» &#00FF66MT-AC v4.0 NEURAL AI (Поведенческий анализ + Автобан через 1ч по статьям) запущен!"));
    }

    private NeuralProfile getProfile(UUID id) {
        return profiles.computeIfAbsent(id, k -> new NeuralProfile());
    }

    private double calcIntervalStdDev(List<Long> stamps) {
        if (stamps.size() < 5) return 99.0;
        List<Double> diffs = new ArrayList<>();
        for (int i = 1; i < stamps.size(); i++) {
            diffs.add((double) (stamps.get(i) - stamps.get(i - 1)));
        }
        double mean = diffs.stream().mapToDouble(Double::doubleValue).average().orElse(50.0);
        double variance = diffs.stream().mapToDouble(d -> Math.pow(d - mean, 2)).average().orElse(100.0);
        return Math.sqrt(variance);
    }

    private String getMtItem(ItemStack is) {
        if (is == null || !is.hasItemMeta()) return "";
        String val = is.getItemMeta().getPersistentDataContainer().get(mtItemKey, PersistentDataType.STRING);
        return val != null ? val : "";
    }

    private boolean isExempt(Player p) {
        return p.isOp()
                || p.hasPermission("mtac.bypass")
                || p.getGameMode() == GameMode.CREATIVE
                || p.getGameMode() == GameMode.SPECTATOR
                || p.isFlying()
                || p.isGliding()
                || p.isInsideVehicle();
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void onClick(PlayerInteractEvent e) {
        if (e.getAction() == Action.LEFT_CLICK_AIR || e.getAction() == Action.LEFT_CLICK_BLOCK) {
            getProfile(e.getPlayer().getUniqueId()).clickTimestamps.add(System.currentTimeMillis());
        }
    }

    // БОЕВОЙ НЕЙРО-АНАЛИЗ (KillAura, MultiAura, SnapAim, Reach, Criticals)
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCombat(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p) || !(e.getEntity() instanceof LivingEntity target)) return;
        if (isExempt(p)) return;

        NeuralProfile np = getProfile(p.getUniqueId());
        long now = System.currentTimeMillis();

        // 1. MultiAura
        if (np.lastHitTarget != null && !np.lastHitTarget.equals(target.getUniqueId()) && (now - np.lastHitTime) < 60L) {
            e.setCancelled(true);
            feedNeural(p, "MultiAura", "Переключение цели за " + (now - np.lastHitTime) + "мс", 25, false);
            return;
        }
        np.lastHitTarget = target.getUniqueId();
        np.lastHitTime = now;

        double pingBonus = Math.min(0.45, p.getPing() * 0.0022);
        Location eye = p.getEyeLocation();
        Vector dir = eye.getDirection().normalize();
        BoundingBox box = target.getBoundingBox().expand(0.32 + pingBonus);

        // 2. Reach
        if (getConfig().getBoolean("checks.reach.enabled", true)) {
            double maxReach = getConfig().getDouble("checks.reach.max-distance", 3.9) + pingBonus;
            if (p.isSprinting()) maxReach += 0.25;

            double cx = Math.max(box.getMinX(), Math.min(eye.getX(), box.getMaxX()));
            double cy = Math.max(box.getMinY(), Math.min(eye.getY(), box.getMaxY()));
            double cz = Math.max(box.getMinZ(), Math.min(eye.getZ(), box.getMaxZ()));
            double exactDist = eye.toVector().distance(new Vector(cx, cy, cz));

            if (exactDist > maxReach) {
                e.setCancelled(true);
                feedNeural(p, "Reach", String.format(Locale.US, "Дистанция %.2f / %.2f бл.", exactDist, maxReach), 18, false);
                return;
            }
        }

        // 3. KillAura / HitBox RayTrace
        if (getConfig().getBoolean("checks.killaura.enabled", true)) {
            double maxReach = getConfig().getDouble("checks.reach.max-distance", 3.9) + pingBonus + 0.6;
            if (eye.distance(target.getLocation()) > 1.1 && box.rayTrace(eye.toVector(), dir, maxReach) == null) {
                Vector toCenter = target.getBoundingBox().getCenter().subtract(eye.toVector()).normalize();
                double angle = Math.toDegrees(dir.angle(toCenter));
                e.setCancelled(true);
                feedNeural(p, "KillAura", String.format(Locale.US, "Удар мимо хитбокса (%.0f°)", angle), 22, false);
                return;
            }
        }

        // 4. Criticals
        if (p.getFallDistance() > 0.0f && p.getFallDistance() < 0.08f && !p.isInWater() && !p.isClimbing()) {
            Block under = p.getLocation().subtract(0, 0.1, 0).getBlock();
            if (!under.getType().isAir()) {
                e.setCancelled(true);
                feedNeural(p, "Criticals", "Микро-прыжок критического удара", 15, false);
            }
        }
    }

    // НЕЙРО-АНАЛИЗ ДВИЖЕНИЯ И ГОЛОВЫ (SnapAim, Fly, SpeedHack, Jesus)
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        NeuralProfile np = getProfile(p.getUniqueId());
        np.packetsThisSec++;

        if (isExempt(p)) {
            np.airTicks = 0;
            np.lastSafeLoc = e.getTo();
            return;
        }

        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null || from.getWorld() != to.getWorld()) return;

        // Проверка резкого разворота головы (SnapAim) перед ударом
        float yawDiff = Math.abs(to.getYaw() - np.lastYaw);
        if (yawDiff > 180) yawDiff = 360 - yawDiff;
        np.lastYaw = to.getYaw();

        if (getConfig().getBoolean("checks.snap-aim.enabled", true)
                && yawDiff >= getConfig().getDouble("checks.snap-aim.max-yaw-delta", 145.0)
                && (System.currentTimeMillis() - np.lastHitTime) < 120L) {
            feedNeural(p, "SnapAim", String.format(Locale.US, "Резкий флик на %.0f° в бою", yawDiff), 16, false);
        }

        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        double dy = to.getY() - from.getY();
        double horiz = Math.hypot(dx, dz);

        Block below = to.clone().subtract(0, 0.3, 0).getBlock();
        boolean inAir = below.getType().isAir() && !p.isClimbing() && !p.isInWater() && !p.isInLava();
        if (!inAir && dy == 0) np.lastSafeLoc = from.clone();

        // Fly
        if (getConfig().getBoolean("checks.fly.enabled", true) && !p.hasPotionEffect(PotionEffectType.LEVITATION) && !p.hasPotionEffect(PotionEffectType.SLOW_FALLING) && p.getNoDamageTicks() <= 0) {
            if (inAir && dy >= -0.04) {
                np.airTicks++;
                if (np.airTicks >= getConfig().getInt("checks.fly.max-air-ticks", 26)) {
                    feedNeural(p, "Fly", "Зависание в воздухе (" + np.airTicks + " тиков)", 22, true);
                    np.airTicks = 0;
                }
            } else {
                np.airTicks = 0;
            }
        }

        // SpeedHack
        if (getConfig().getBoolean("checks.speed.enabled", true) && horiz > 0.12 && p.getNoDamageTicks() <= 0) {
            double maxSpd = getConfig().getDouble("checks.speed.max-horizontal-speed", 0.82);
            if (p.hasPotionEffect(PotionEffectType.SPEED)) {
                maxSpd += (p.getPotionEffect(PotionEffectType.SPEED).getAmplifier() + 1) * 0.18;
            }
            if ("hermes_boots".equals(getMtItem(p.getInventory().getBoots()))) maxSpd += 0.25;
            if ("talisman_speed".equals(getMtItem(p.getInventory().getItemInOffHand()))) maxSpd += 0.25;
            if (below.getType().name().contains("ICE") || below.getType().name().contains("SLIME")) maxSpd += 0.38;

            if (horiz > maxSpd && dy >= -0.35) {
                feedNeural(p, "SpeedHack", String.format(Locale.US, "Скорость %.2f / %.2f", horiz, maxSpd), 16, true);
            }
        }

        // Jesus
        if (getConfig().getBoolean("checks.jesus.enabled", true)) {
            Block feet = to.getBlock();
            Block under = to.clone().subtract(0, 0.15, 0).getBlock();
            if (feet.getType().isAir() && (under.getType() == Material.WATER || under.getType() == Material.LAVA) && horiz > 0.30 && Math.abs(dy) < 0.02) {
                feedNeural(p, "Jesus", "Ходьба по воде/лаве", 20, true);
            }
        }
    }
    // ИИ ИНВЕНТАРЯ (ChestStealer + InventoryMove)
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInvClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p) || isExempt(p)) return;
        NeuralProfile np = getProfile(p.getUniqueId());
        long now = System.currentTimeMillis();

        // 1. InventoryMove
        if (getConfig().getBoolean("checks.inventorymove.enabled", true)) {
            if (p.isSprinting() || p.getVelocity().lengthSquared() > 0.12) {
                e.setCancelled(true);
                feedNeural(p, "InventoryMove", "Клик в инвентаре на ходу", 12, false);
                return;
            }
        }

        // 2. ChestStealer (мгновенное забирание предметов из сундука)
        if (getConfig().getBoolean("checks.cheststealer.enabled", true)
                && e.getClickedInventory() != null
                && e.getClickedInventory().getType() != InventoryType.PLAYER
                && e.getCurrentItem() != null && !e.getCurrentItem().getType().isAir()) {
            long diff = now - np.lastInvClickTime;
            np.lastInvClickTime = now;
            long minMs = getConfig().getLong("checks.cheststealer.min-click-delay-ms", 32L);
            if (diff < minMs) {
                np.fastInvStreak++;
                if (np.fastInvStreak >= 4) {
                    e.setCancelled(true);
                    feedNeural(p, "ChestStealer", "Авто-лут сундука (" + diff + "мс/предмет)", 20, false);
                    np.fastInvStreak = 0;
                }
            } else {
                np.fastInvStreak = 0;
            }
        }
    }

    // ИИ ШАХТЫ (X-Ray поведенческий детектор без ложных банов за быструю кирку)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent e) {
        Player p = e.getPlayer();
        if (isExempt(p)) return;

        if (getConfig().getBoolean("checks.xray-ai.enabled", true)) {
            Material m = e.getBlock().getType();
            if (m == Material.DIAMOND_ORE || m == Material.DEEPSLATE_DIAMOND_ORE || m == Material.ANCIENT_DEBRIS) {
                NeuralProfile np = getProfile(p.getUniqueId());
                long now = System.currentTimeMillis();
                if (now - np.veinWindowStart > 180_000L) {
                    np.veinWindowStart = now;
                    np.diamondVeinsFound = 0;
                }
                np.diamondVeinsFound++;
                int maxVeins = getConfig().getInt("checks.xray-ai.max-veins-per-3min", 6);
                if (np.diamondVeinsFound > maxVeins) {
                    np.diamondVeinsFound = 0;
                    feedNeural(p, "XRayAI", "Найдено " + (maxVeins + 1) + " жил алмазов/незерита за 3 мин", 26, false);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent e) {
        Player p = e.getPlayer();
        if (isExempt(p)) return;
        Block placed = e.getBlockPlaced();
        if (placed.getY() < p.getLocation().getY() && p.isSprinting() && p.getLocation().getPitch() < 45.0f) {
            e.setCancelled(true);
            feedNeural(p, "Scaffold", "Застройка под себя без взгляда вниз", 18, false);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFall(EntityDamageEvent e) {
        if (!getConfig().getBoolean("checks.nofall.enabled", true)) return;
        if (e.getEntity() instanceof Player p && e.getCause() == EntityDamageEvent.DamageCause.FALL) {
            if (isExempt(p) || "hermes_boots".equals(getMtItem(p.getInventory().getBoots()))) return;
            if (p.getFallDistance() > 5.5 && e.getFinalDamage() <= 0.1) {
                feedNeural(p, "NoFall", "Падение с " + (int) p.getFallDistance() + "м без урона", 20, false);
            }
        }
    }
    // ЯДРО НЕЙРОСЕТИ: НАКОПЛЕНИЕ РИСКА -> РЕПОРТ -> ОТЛОЖЕННЫЙ БАН ЧЕРЕЗ 1 ЧАС ПО СТАТЬЕ ПРАВИЛ
    private void feedNeural(Player p, String checkName, String details, int riskDelta, boolean setback) {
        UUID id = p.getUniqueId();
        NeuralProfile np = getProfile(id);

        if (setback && np.lastSafeLoc != null) {
            p.teleport(np.lastSafeLoc);
        }

        np.riskScore = Math.min(100, np.riskScore + riskDelta);
        np.checkHits.put(checkName, np.checkHits.getOrDefault(checkName, 0) + 1);

        int threshold = getConfig().getInt("ai-punishment.risk-threshold", 100);
        long now = System.currentTimeMillis();

        // Информируем модерацию при высоком риске (>= 60%) раз в 12 сек
        if (np.riskScore >= 60 && now - np.lastAlertTime >= 12_000L) {
            np.lastAlertTime = now;
            sendStaffAlert(p, checkName, details, np.riskScore, pendingBans.containsKey(id));
        }

        // Если ИИ достиг 100% уверенности — отправляем репорт и ставим в очередь бана через 1 час
        if (np.riskScore >= threshold && !pendingBans.containsKey(id)) {
            np.riskScore = 0;

            // Определяем главный детект игрока
            String topCheck = np.checkHits.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .orElse(checkName);
            np.checkHits.clear();

            String article = getConfig().getString("articles." + topCheck + ".article", "п. 1.1");
            String duration = getConfig().getString("articles." + topCheck + ".duration", "14d");
            String reason = getConfig().getString("articles." + topCheck + ".reason", "Использование читов (" + topCheck + ")");

            // 1. Отправляем репорт в MirTimePunish (/acreport)
            if (getConfig().getBoolean("link-mirtime-punish", true) && Bukkit.getPluginManager().isPluginEnabled("MirTimePunish")) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "acreport " + p.getName() + " [AI 100%] " + topCheck + " (" + article + " — " + details + ")");
            }

            // 2. Ставим отложенный бан через 60 минут (1 час), если никто из модераторов не отреагирует
            if (getConfig().getBoolean("ai-punishment.enabled", true)) {
                long delayMins = Math.max(1, getConfig().getLong("ai-punishment.delay-minutes", 60));
                long execAt = now + delayMins * 60_000L;
                PendingBan pb = new PendingBan(id, p.getName(), topCheck, article, duration, reason, execAt);
                pendingBans.put(id, pb);

                String prefix = getConfig().getString("prefix", "&#0055ff&l[MT-AI] &8» ");
                TextComponent warn = new TextComponent(color(prefix + "&#FF2A55&lИИ-ДЕТЕКТ 100%: &f" + p.getName()
                        + " &8(&e" + article + " • " + topCheck + "&8) &7— автобан на &#FF2A55" + duration + " &7через &#00E5FF" + delayMins + " мин.&7, если не проверить! "));
                TextComponent btnPardon = new TextComponent(color("&#00FF66&l[ОТМЕНИТЬ БАН]"));
                btnPardon.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/mtac pardon " + p.getName()));

                for (Player staff : Bukkit.getOnlinePlayers()) {
                    if (staff.hasPermission("mtac.alerts")) {
                        staff.spigot().sendMessage(warn, btnPardon);
                        staff.playSound(staff.getLocation(), Sound.ENTITY_WITHER_SPAWN, 0.4f, 1.6f);
                    }
                }
            }
        }
    }

    private void executeDelayedBan(PendingBan pb) {
        String cmd = getConfig().getString("ai-punishment.command-template", "tempban %player% %time% [MT-AI] Нарушение %article% (%reason%)")
                .replace("%player%", pb.playerName)
                .replace("%time%", pb.duration)
                .replace("%article%", pb.article)
                .replace("%reason%", pb.reason);

        String prefix = getConfig().getString("prefix", "&#0055ff&l[MT-AI] &8» ");
        Bukkit.broadcastMessage(color(prefix + "&#FF2A55&lНейросеть заблокировала &f" + pb.playerName + " &#FF2A55&lпо статье &e" + pb.article + " &7(" + pb.reason + ") &fна &#FF2A55" + pb.duration + "&f!"));
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
    }

    private void sendStaffAlert(Player p, String checkName, String details, int risk, boolean inQueue) {
        String prefix = getConfig().getString("prefix", "&#0055ff&l[MT-AI] &8» ");
        String queueTag = inQueue ? " &#FF2A55[В ОЧЕРЕДИ НА БАН]" : "";
        TextComponent msg = new TextComponent(color(prefix + "&c" + p.getName() + " &8[&#00E5FFРиск ИИ: &e" + risk + "%&8] &f" + checkName + " &7(" + details + ")" + queueTag + " "));
        TextComponent btnTp = new TextComponent(color("&#00FF66&l[СЛЕДИТЬ] "));
        btnTp.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/tp " + p.getName()));
        TextComponent btnCheck = new TextComponent(color("&#FF2A55&l[ПРОВЕРКА]"));
        btnCheck.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/check " + p.getName()));

        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("mtac.alerts")) {
                staff.spigot().sendMessage(msg, btnTp, btnCheck);
                staff.playSound(staff.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.7f, 1.5f);
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String prefix = getConfig().getString("prefix", "&#0055ff&l[MT-AI] &8» ");
        if (args.length == 0) {
            sender.sendMessage(color(prefix + "&fMT-AC v4.0 NEURAL AI • В очереди на бан: &#00FF66" + pendingBans.size()));
            sender.sendMessage(color("&7Команды: &#00E5FF/mtac queue &8| &#00E5FF/mtac pardon <ник> &8| &#00E5FF/mtac reload"));
            return true;
        }
        String sub = args.toLowerCase();
        if (sub.equals("reload")) {
            reloadConfig();
            sender.sendMessage(color(prefix + "&#00FF66Конфигурация MT-AC v4.0 NEURAL AI перезагружена!"));
            return true;
        }
        if (sub.equals("queue")) {
            if (pendingBans.isEmpty()) {
                sender.sendMessage(color(prefix + "&7Очередь отложенных ИИ-банов сейчас пуста."));
                return true;
            }
            long now = System.currentTimeMillis();
            sender.sendMessage(color(prefix + "&#00E5FF&lОчередь отложенных ИИ-банов:"));
            for (PendingBan pb : pendingBans.values()) {
                long leftMins = Math.max(1, (pb.executeAt - now) / 60_000L);
                sender.sendMessage(color(" &c• &f" + pb.playerName + " &8(&e" + pb.article + " • " + pb.topCheck + "&8) &7— бан на &#FF2A55" + pb.duration + " &7через &#00FF66" + leftMins + " мин."));
            }
            return true;
        }
        if (sub.equals("pardon") && args.length >= 2) {
            String targetName = args;
            UUID found = null;
            for (PendingBan pb : pendingBans.values()) {
                if (pb.playerName.equalsIgnoreCase(targetName)) {
                    found = pb.uuid;
                    break;
                }
            }
            if (found != null) {
                pendingBans.remove(found);
                profiles.remove(found);
                sender.sendMessage(color(prefix + "&#00FF66Отложенный ИИ-бан для игрока &f" + targetName + " &#00FF66успешно отменён!"));
            } else {
                sender.sendMessage(color(prefix + "&cИгрок &f" + targetName + " &cне найден в очереди на ИИ-бан."));
            }
            return true;
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length == 1) return List.of("queue", "pardon", "reload");
        if (args.length == 2 && args.equalsIgnoreCase("pardon")) {
            List<String> names = new ArrayList<>();
            for (PendingBan pb : pendingBans.values()) names.add(pb.playerName);
            return names;
        }
        return Collections.emptyList();
    }

    public static String color(String text) {
        if (text == null) return "";
        Pattern pattern = Pattern.compile("&#([A-Fa-f0-9]{6})");
        Matcher matcher = pattern.matcher(text);
        StringBuffer buffer = new StringBuffer();
        while (matcher.find()) {
            String hex = matcher.group(1);
            StringBuilder rep = new StringBuilder("§x");
            for (char c : hex.toCharArray()) rep.append('§').append(c);
            matcher.appendReplacement(buffer, rep.toString());
        }
        matcher.appendTail(buffer);
        return ChatColor.translateAlternateColorCodes('&', buffer.toString());
    }
}
