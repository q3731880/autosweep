package com.example.autosweep;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AutoSweepClient implements ClientModInitializer {
    private static boolean autoDriving = false;
    private static int pauseTicks = 0;
    private static boolean pausedByFull = false;
    private static int messageCooldown = 0;

    private static KeyMapping toggleKey;
    private static KeyMapping settingsKey;

    private static SweepPlan plan = null;
    private static BlockPos currentTarget = null;
    private static int blockedTicks = 0;
    private static int avoidTicks = 0;
    private static int avoidSign = 1;
    private static int lastFeetY = Integer.MIN_VALUE;

    private static class Row {
        final int rowCoord; // Z if axis==0, X if axis==1
        final List<BlockPos> sites = new ArrayList<>();
        Row(int rowCoord) { this.rowCoord = rowCoord; }
    }

    private static class SweepPlan {
        int layerY;
        int axis; // 0: walk along X (rows are Z), 1: walk along Z (rows are X)
        int minX, maxX, minZ, maxZ;
        final List<Row> rows = new ArrayList<>();
        int rowIndex = 0;
        int dir = 1;
        boolean finished = false;
        final Set<BlockPos> visited = new HashSet<>();
    }

    @Override
    public void onInitializeClient() {
        Config.load();
        tryReadLaonongminSelection();

        InputConstants.Key keyG = InputConstants.getKey("key.keyboard.g");
        InputConstants.Key keyO = InputConstants.getKey("key.keyboard.o");

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autosweep.toggle",
                keyG.getType(),
                keyG.getValue(),
                KeyMapping.Category.GAMEPLAY
        ));

        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autosweep.settings",
                keyO.getType(),
                keyO.getValue(),
                KeyMapping.Category.GAMEPLAY
        ));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (client.player != null) {
                tryReadLaonongminSelection();
                client.player.sendSystemMessage(Component.literal(
                        "§a[AutoSweep] 1.7 割草机蛇形扫田已加载！G 开关 / O 设置，扫完一排自动换下一排掉头"
                ));
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(
                        ClientCommands.literal("autosweep")
                                .executes(context -> {
                                    toggleEnabled(Minecraft.getInstance());
                                    context.getSource().sendFeedback(Component.literal("AutoSweep " + (Config.enabled ? "开启" : "关闭")));
                                    return 1;
                                })
                                .then(ClientCommands.literal("on").executes(context -> {
                                    Config.enabled = true;
                                    Config.save();
                                    plan = null;
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 开启"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("off").executes(context -> {
                                    Config.enabled = false;
                                    pausedByFull = false;
                                    resetSweep(Minecraft.getInstance());
                                    Config.save();
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 关闭"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("pos1").executes(context -> {
                                    Minecraft client = Minecraft.getInstance();
                                    if (client.player == null) return 0;
                                    BlockPos p = client.player.blockPosition().below();
                                    Config.x1 = p.getX();
                                    Config.y1 = p.getY();
                                    Config.z1 = p.getZ();
                                    Config.manualSelection = true;
                                    Config.save();
                                    plan = null;
                                    context.getSource().sendFeedback(Component.literal("§a角点1: " + p.getX() + ", " + p.getY() + ", " + p.getZ()));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("pos2").executes(context -> {
                                    Minecraft client = Minecraft.getInstance();
                                    if (client.player == null) return 0;
                                    BlockPos p = client.player.blockPosition().below();
                                    Config.x2 = p.getX();
                                    Config.y2 = p.getY();
                                    Config.z2 = p.getZ();
                                    Config.manualSelection = true;
                                    Config.save();
                                    plan = null;
                                    context.getSource().sendFeedback(Component.literal("§a角点2: " + p.getX() + ", " + p.getY() + ", " + p.getZ()));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("readlaonongmin").executes(context -> {
                                    boolean ok = tryReadLaonongminSelection();
                                    plan = null;
                                    context.getSource().sendFeedback(Component.literal(ok
                                            ? "§a已读取老农民选区: " + Config.x1 + "," + Config.z1 + " -> " + Config.x2 + "," + Config.z2
                                            : "§c未找到老农民选区，请用 /autosweep pos1 和 pos2"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("reset").executes(context -> {
                                    plan = null;
                                    currentTarget = null;
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 已重置当前层扫田进度"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("settings").executes(context -> {
                                    Minecraft client = Minecraft.getInstance();
                                    client.gui.setScreen(new ConfigScreen());
                                    return 1;
                                }))
                )
        );

        ClientTickEvents.START_CLIENT_TICK.register((Minecraft client) -> {
            LocalPlayer player = client.player;
            if (player == null || client.level == null) return;

            if (messageCooldown > 0) messageCooldown--;

            if (toggleKey != null) {
                while (toggleKey.consumeClick()) {
                    toggleEnabled(client);
                    player.sendSystemMessage(Component.literal(
                            "§a[AutoSweep] 扫田 -> " + (Config.enabled ? "§a开启" : "§c关闭")
                    ));
                }
            }

            if (settingsKey != null) {
                while (settingsKey.consumeClick()) {
                    client.gui.setScreen(new ConfigScreen());
                }
            }

            if (client.gui.screen() != null || player.isSpectator() || player.isDeadOrDying()) {
                stopMoving(client);
                return;
            }

            if (Config.highlightDrops) {
                AABB area = player.getBoundingBox().inflate(14, 6, 14);
                List<ItemEntity> items = client.level.getEntitiesOfClass(
                        ItemEntity.class,
                        area,
                        item -> item.isAlive()
                                && !item.getItem().isEmpty()
                                && (!Config.onlyNetherWart || item.getItem().is(Items.NETHER_WART))
                );
                for (ItemEntity item : items) {
                    item.setGlowingTag(true);
                }
            }

            if (!Config.enabled) {
                pausedByFull = false;
                stopMoving(client);
                return;
            }

            if (pauseTicks > 0) {
                pauseTicks--;
                stopMoving(client);
                return;
            }

            boolean manualInput = player.isShiftKeyDown()
                    || client.options.keyDown.isDown()
                    || client.options.keyLeft.isDown()
                    || client.options.keyRight.isDown()
                    || (!autoDriving && client.options.keyJump.isDown())
                    || (!autoDriving && client.options.keyUp.isDown());

            if (manualInput) {
                pauseTicks = 15;
                stopMoving(client);
                return;
            }

            if (Config.pauseWhenFull && !hasSpace(player)) {
                stopMoving(client);
                if (!pausedByFull) {
                    pausedByFull = true;
                    if (messageCooldown <= 0) {
                        player.sendSystemMessage(Component.literal("§c[AutoSweep] 背包已满，暂停。腾出空位后继续。"));
                        messageCooldown = 80;
                    }
                }
                return;
            }
            if (pausedByFull && hasSpace(player)) {
                pausedByFull = false;
                player.sendSystemMessage(Component.literal("§a[AutoSweep] 背包有空位，继续。"));
            }

            BlockPos below = player.blockPosition().below();
            BlockState belowState = client.level.getBlockState(below);
            if (!belowState.is(Blocks.SOUL_SAND) && !belowState.is(Blocks.NETHER_WART)) {
                stopMoving(client);
                return;
            }
            int layerY = below.getY();

            if (lastFeetY != layerY) {
                lastFeetY = layerY;
                plan = null;
                currentTarget = null;
            }

            if (plan == null || plan.finished && plan.layerY != layerY) {
                plan = buildPlan(client, player, layerY);
                currentTarget = null;
                blockedTicks = 0;
                avoidTicks = 0;
                if (plan == null || plan.rows.isEmpty()) {
                    stopMoving(client);
                    if (messageCooldown <= 0) {
                        player.sendSystemMessage(Component.literal("§c[AutoSweep] 当前层没找到灵魂沙/地狱疣，检查选区或先站到田上。"));
                        messageCooldown = 100;
                    }
                    return;
                }
            }

            if (plan.finished) {
                stopMoving(client);
                if (messageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal("§a[AutoSweep] 本层扫完。要换层直接手动走上去/跳上去，会自动按新层继续。"));
                    messageCooldown = 100;
                }
                return;
            }

            if (currentTarget == null) {
                currentTarget = pickNextTarget(client, player);
                if (currentTarget == null) {
                    plan.finished = true;
                    stopMoving(client);
                    return;
                }
            }

            Vec3 center = Vec3.atCenterOf(currentTarget);
            double dx = center.x - player.getX();
            double dz = center.z - player.getZ();
            double horizSq = dx * dx + dz * dz;
            double targetFeetY = currentTarget.getY() + 1.0;

            if (horizSq <= 0.95 * 0.95 && Math.abs(targetFeetY - player.getY()) <= 1.5) {
                plan.visited.add(currentTarget);
                currentTarget = null;
                blockedTicks = 0;
                avoidTicks = 0;
                return;
            }

            boolean colliding = player.horizontalCollision && player.onGround();
            if (colliding) {
                blockedTicks++;
                if (avoidTicks <= 0 && blockedTicks >= 6) {
                    avoidTicks = 18;
                    avoidSign = -avoidSign;
                    blockedTicks = 0;
                }
                if (blockedTicks >= 45) {
                    plan.visited.add(currentTarget);
                    currentTarget = null;
                    blockedTicks = 0;
                    avoidTicks = 0;
                    stopMoving(client);
                    return;
                }
            } else {
                blockedTicks = Math.max(0, blockedTicks - 1);
            }

            float baseYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
            float yawOffset = 0.0F;
            if (avoidTicks > 0) {
                avoidTicks--;
                yawOffset = 55.0F * avoidSign;
            }
            float targetYaw = baseYaw + yawOffset;
            float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
            player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -12.0F, 12.0F));

            float targetPitch = horizSq > 4.0 ? 22.0F : 30.0F;
            player.setXRot(player.getXRot() + Mth.clamp(targetPitch - player.getXRot(), -8.0F, 8.0F));

            client.options.keyUp.setDown(true);
            client.options.keySprint.setDown(false);
            client.options.keyJump.setDown(false);
            autoDriving = true;
        });
    }

    private static void toggleEnabled(Minecraft client) {
        Config.enabled = !Config.enabled;
        if (!Config.enabled) {
            pausedByFull = false;
            resetSweep(client);
        } else {
            tryReadLaonongminSelection();
            plan = null;
            currentTarget = null;
        }
        Config.save();
    }

    private static void resetSweep(Minecraft client) {
        plan = null;
        currentTarget = null;
        blockedTicks = 0;
        avoidTicks = 0;
        stopMoving(client);
    }

    private static void stopMoving(Minecraft client) {
        if (autoDriving || client.options.keyUp.isDown() || client.options.keyJump.isDown()) {
            if (autoDriving) {
                client.options.keyUp.setDown(false);
                client.options.keySprint.setDown(false);
                client.options.keyJump.setDown(false);
            }
            autoDriving = false;
        }
    }

    private static SweepPlan buildPlan(Minecraft client, LocalPlayer player, int layerY) {
        int minX, maxX, minZ, maxZ;

        if (Config.manualSelection && Config.x1 != 0 && Config.x2 != 0 || Config.hasSelection()) {
            minX = Math.min(Config.x1, Config.x2);
            maxX = Math.max(Config.x1, Config.x2);
            minZ = Math.min(Config.z1, Config.z2);
            maxZ = Math.max(Config.z1, Config.z2);
        } else {
            int[] bounds = autoDetectBounds(client, player.blockPosition().below());
            if (bounds == null) return null;
            minX = bounds[0]; maxX = bounds[1]; minZ = bounds[2]; maxZ = bounds[3];
        }

        boolean alongX;
        float yaw = Mth.wrapDegrees(player.getYRot());
        float absYaw = Math.abs(yaw);
        if (absYaw >= 45 && absYaw <= 135) {
            alongX = true;
        } else if (maxX - minX >= maxZ - minZ) {
            alongX = true;
        } else {
            alongX = false;
        }

        SweepPlan p = new SweepPlan();
        p.layerY = layerY;
        p.axis = alongX ? 0 : 1;
        p.minX = minX; p.maxX = maxX; p.minZ = minZ; p.maxZ = maxZ;

        Map<Integer, Row> rowMap = new HashMap<>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                BlockPos pos = new BlockPos(x, layerY, z);
                BlockState st = client.level.getBlockState(pos);
                if (!st.is(Blocks.SOUL_SAND) && !st.is(Blocks.NETHER_WART)) continue;
                int key = alongX ? z : x;
                Row r = rowMap.computeIfAbsent(key, Row::new);
                r.sites.add(pos);
            }
        }
        if (rowMap.isEmpty()) return null;

        p.rows.addAll(rowMap.values());
        p.rows.sort(Comparator.comparingInt(r -> r.rowCoord));
        for (Row r : p.rows) {
            if (alongX) {
                r.sites.sort(Comparator.comparingInt(BlockPos::getX));
            } else {
                r.sites.sort(Comparator.comparingInt(BlockPos::getZ));
            }
        }

        int playerCoord = alongX ? player.blockPosition().getZ() : player.blockPosition().getX();
        int bestIdx = 0;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = 0; i < p.rows.size(); i++) {
            int d = Math.abs(p.rows.get(i).rowCoord - playerCoord);
            if (d < bestDiff) {
                bestDiff = d;
                bestIdx = i;
            }
        }
        p.rowIndex = bestIdx;

        Row startRow = p.rows.get(bestIdx);
        if (alongX) {
            double toMin = Math.abs(player.getX() - startRow.sites.get(0).getX());
            double toMax = Math.abs(player.getX() - startRow.sites.get(startRow.sites.size() - 1).getX());
            p.dir = toMin <= toMax ? 1 : -1;
        } else {
            double toMin = Math.abs(player.getZ() - startRow.sites.get(0).getZ());
            double toMax = Math.abs(player.getZ() - startRow.sites.get(startRow.sites.size() - 1).getZ());
            p.dir = toMin <= toMax ? 1 : -1;
        }
        return p;
    }

    private static BlockPos pickNextTarget(Minecraft client, LocalPlayer player) {
        if (plan == null) return null;
        while (plan.rowIndex < plan.rows.size()) {
            Row row = plan.rows.get(plan.rowIndex);
            BlockPos candidate = pickInRow(row, player);
            if (candidate != null) return candidate;

            plan.rowIndex++;
            if (plan.rowIndex >= plan.rows.size()) {
                plan.finished = true;
                return null;
            }
            plan.dir = -plan.dir;
        }
        plan.finished = true;
        return null;
    }

    private static BlockPos pickInRow(Row row, LocalPlayer player) {
        if (plan.axis == 0) {
            BlockPos best = null;
            if (plan.dir > 0) {
                for (BlockPos s : row.sites) {
                    if (plan.visited.contains(s)) continue;
                    if (s.getX() + 0.5 >= player.getX() - 0.4) {
                        if (best == null || s.getX() < best.getX()) best = s;
                    }
                }
            } else {
                for (BlockPos s : row.sites) {
                    if (plan.visited.contains(s)) continue;
                    if (s.getX() + 0.5 <= player.getX() + 0.4) {
                        if (best == null || s.getX() > best.getX()) best = s;
                    }
                }
            }
            if (best != null) return best;
            for (BlockPos s : row.sites) {
                if (!plan.visited.contains(s)) return s;
            }
            return null;
        } else {
            BlockPos best = null;
            if (plan.dir > 0) {
                for (BlockPos s : row.sites) {
                    if (plan.visited.contains(s)) continue;
                    if (s.getZ() + 0.5 >= player.getZ() - 0.4) {
                        if (best == null || s.getZ() < best.getZ()) best = s;
                    }
                }
            } else {
                for (BlockPos s : row.sites) {
                    if (plan.visited.contains(s)) continue;
                    if (s.getZ() + 0.5 <= player.getZ() + 0.4) {
                        if (best == null || s.getZ() > best.getZ()) best = s;
                    }
                }
            }
            if (best != null) return best;
            for (BlockPos s : row.sites) {
                if (!plan.visited.contains(s)) return s;
            }
            return null;
        }
    }

    private static int[] autoDetectBounds(Minecraft client, BlockPos start) {
        if (client.level == null) return null;
        Set<BlockPos> seen = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        queue.add(start.immutable());
        seen.add(start.immutable());
        int minX = start.getX(), maxX = start.getX(), minZ = start.getZ(), maxZ = start.getZ();
        int count = 0;
        int limit = 2500;

        while (!queue.isEmpty() && count < limit) {
            BlockPos cur = queue.poll();
            count++;
            if (cur.getX() < minX) minX = cur.getX();
            if (cur.getX() > maxX) maxX = cur.getX();
            if (cur.getZ() < minZ) minZ = cur.getZ();
            if (cur.getZ() > maxZ) maxZ = cur.getZ();

            BlockState st = client.level.getBlockState(cur);
            if (!st.is(Blocks.SOUL_SAND) && !st.is(Blocks.NETHER_WART)) continue;

            int[][] dirs = {{1,0},{-1,0},{0,1},{0,-1}};
            for (int[] d : dirs) {
                BlockPos n = cur.offset(d[0], 0, d[1]);
                if (seen.add(n)) queue.add(n);
            }
        }
        if (count < 4) return null;
        return new int[]{minX, maxX, minZ, maxZ};
    }

    private static boolean hasSpace(LocalPlayer player) {
        var inv = player.getInventory();
        int size = Math.min(inv.getContainerSize(), 36);
        for (int i = 0; i < size; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) return true;
            if (stack.is(Items.NETHER_WART) && stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    private static boolean tryReadLaonongminSelection() {
        if (Config.manualSelection) return Config.hasSelection();
        List<Path> candidates = new ArrayList<>();
        Path cfgDir = FabricLoader.getInstance().getConfigDir();
        candidates.add(cfgDir.resolve("laonongmin.json"));
        candidates.add(cfgDir.resolve("laonongmin.properties"));
        candidates.add(cfgDir.resolve("laonongmin/client.json"));
        candidates.add(cfgDir.resolve("laonongmin/config.json"));
        candidates.add(cfgDir.resolve("laonongmin/laonongmin.json"));

        Pattern numPat = Pattern.compile("-?\\d+");
        for (Path p : candidates) {
            if (!Files.exists(p)) continue;
            try {
                String text = Files.readString(p, StandardCharsets.UTF_8);
                List<Integer> nums = new ArrayList<>();
                Matcher m = numPat.matcher(text);
                while (m.find() && nums.size() < 8) {
                    try { nums.add(Integer.parseInt(m.group())); } catch (Exception ignored) {}
                }
                if (nums.size() >= 6) {
                    Config.x1 = nums.get(0);
                    Config.y1 = nums.get(1);
                    Config.z1 = nums.get(2);
                    Config.x2 = nums.get(3);
                    Config.y2 = nums.get(4);
                    Config.z2 = nums.get(5);
                    Config.manualSelection = true;
                    Config.save();
                    return true;
                }
            } catch (Exception ignored) {}
        }
        return Config.hasSelection();
    }

    public static class Config {
        public static boolean enabled = false;
        public static boolean manualSelection = false;
        public static int x1 = 0, y1 = 0, z1 = 0, x2 = 0, y2 = 0, z2 = 0;
        public static boolean pauseWhenFull = true;
        public static boolean highlightDrops = true;
        public static boolean onlyNetherWart = true;

        public static boolean hasSelection() {
            return manualSelection && (x1 != 0 || z1 != 0 || x2 != 0 || z2 != 0);
        }

        private static Path path() {
            return FabricLoader.getInstance().getConfigDir().resolve("autosweep.properties");
        }

        public static void load() {
            Path p = path();
            if (!Files.exists(p)) return;
            Properties prop = new Properties();
            try (InputStream in = Files.newInputStream(p)) {
                prop.load(in);
                enabled = Boolean.parseBoolean(prop.getProperty("enabled", "false"));
                manualSelection = Boolean.parseBoolean(prop.getProperty("manualSelection", "false"));
                x1 = Integer.parseInt(prop.getProperty("x1", "0"));
                y1 = Integer.parseInt(prop.getProperty("y1", "0"));
                z1 = Integer.parseInt(prop.getProperty("z1", "0"));
                x2 = Integer.parseInt(prop.getProperty("x2", "0"));
                y2 = Integer.parseInt(prop.getProperty("y2", "0"));
                z2 = Integer.parseInt(prop.getProperty("z2", "0"));
                pauseWhenFull = Boolean.parseBoolean(prop.getProperty("pauseWhenFull", "true"));
                highlightDrops = Boolean.parseBoolean(prop.getProperty("highlightDrops", "true"));
                onlyNetherWart = Boolean.parseBoolean(prop.getProperty("onlyNetherWart", "true"));
            } catch (Exception ignored) {}
        }

        public static void save() {
            Path p = path();
            Properties prop = new Properties();
            prop.setProperty("enabled", String.valueOf(enabled));
            prop.setProperty("manualSelection", String.valueOf(manualSelection));
            prop.setProperty("x1", String.valueOf(x1));
            prop.setProperty("y1", String.valueOf(y1));
            prop.setProperty("z1", String.valueOf(z1));
            prop.setProperty("x2", String.valueOf(x2));
            prop.setProperty("y2", String.valueOf(y2));
            prop.setProperty("z2", String.valueOf(z2));
            prop.setProperty("pauseWhenFull", String.valueOf(pauseWhenFull));
            prop.setProperty("highlightDrops", String.valueOf(highlightDrops));
            prop.setProperty("onlyNetherWart", String.valueOf(onlyNetherWart));
            try {
                Files.createDirectories(p.getParent());
                try (OutputStream out = Files.newOutputStream(p)) {
                    prop.store(out, "AutoSweep Config");
                }
            } catch (Exception ignored) {}
        }
    }

    public static class ConfigScreen extends Screen {
        public ConfigScreen() {
            super(Component.literal("AutoSweep 设置"));
        }

        @Override
        protected void init() {
            int cx = this.width / 2;
            int y = this.height / 4;

            this.addRenderableWidget(Button.builder(
                    Component.literal("扫田: " + (Config.enabled ? "§a开" : "§c关")),
                    b -> {
                        Config.enabled = !Config.enabled;
                        if (!Config.enabled) resetSweep(Minecraft.getInstance());
                        Config.save();
                        b.setMessage(Component.literal("扫田: " + (Config.enabled ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("满包自动暂停: " + (Config.pauseWhenFull ? "§a开" : "§c关")),
                    b -> {
                        Config.pauseWhenFull = !Config.pauseWhenFull;
                        Config.save();
                        b.setMessage(Component.literal("满包自动暂停: " + (Config.pauseWhenFull ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 24, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("高亮可见掉落物: " + (Config.highlightDrops ? "§a开" : "§c关")),
                    b -> {
                        Config.highlightDrops = !Config.highlightDrops;
                        Config.save();
                        b.setMessage(Component.literal("高亮可见掉落物: " + (Config.highlightDrops ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 48, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.lit
