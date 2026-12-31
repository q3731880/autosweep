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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

public class AutoSweepClient implements ClientModInitializer {
    private static boolean autoDriving = false;
    private static int pauseTicks = 0;
    private static boolean pausedByFull = false;
    private static int fullMessageCooldown = 0;
    private static int otherLayerHintCooldown = 0;

    private static BlockPos currentTarget = null;
    private static int rescanCooldown = 0;
    private static int blockedTicks = 0;
    private static int avoidTicks = 0;
    private static int avoidSign = 1;

    private static Integer sweepRowZ = null;
    private static int sweepDir = 1;
    private static boolean rowReversed = false;
    private static int lastLayerY = Integer.MIN_VALUE;
    private static final Set<Integer> completedRows = new HashSet<>();

    private static final Map<BlockPos, Long> visitedBlocks = new HashMap<>();
    private static final Map<BlockPos, Long> skippedBlocks = new HashMap<>();

    private static KeyMapping toggleKey;
    private static KeyMapping settingsKey;

    @Override
    public void onInitializeClient() {
        Config.load();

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
                client.player.sendSystemMessage(
                        Component.literal("§a[AutoSweep] 1.5 排扫稳走版已加载！G 开关 / O 设置，自动按排蛇形扫田")
                );
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(
                        ClientCommands.literal("autosweep")
                                .executes(context -> {
                                    toggleEnabled(Minecraft.getInstance());
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 扫田 " + (Config.enabled ? "开启" : "关闭")));
                                    return 1;
                                })
                                .then(ClientCommands.literal("on").executes(context -> {
                                    Config.enabled = true;
                                    Config.save();
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 扫田开启"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("off").executes(context -> {
                                    Config.enabled = false;
                                    pausedByFull = false;
                                    currentTarget = null;
                                    resetSweepState();
                                    resetMovementState(Minecraft.getInstance());
                                    Config.save();
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 扫田关闭"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("reset").executes(context -> {
                                    visitedBlocks.clear();
                                    skippedBlocks.clear();
                                    currentTarget = null;
                                    resetSweepState();
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 已清除已扫记录，将重扫当前层"));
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

            if (fullMessageCooldown > 0) fullMessageCooldown--;
            if (otherLayerHintCooldown > 0) otherLayerHintCooldown--;
            if (rescanCooldown > 0) rescanCooldown--;

            if (toggleKey != null) {
                while (toggleKey.consumeClick()) {
                    toggleEnabled(client);
                    player.sendSystemMessage(Component.literal(
                            "§a[AutoSweep] 扫田切换 -> " + (Config.enabled ? "§a开启" : "§c关闭")
                    ));
                }
            }

            if (settingsKey != null) {
                while (settingsKey.consumeClick()) {
                    client.gui.setScreen(new ConfigScreen());
                }
            }

            if (client.gui.screen() != null || player.isSpectator() || player.isDeadOrDying()) {
                stopAutoDrive(client);
                return;
            }

            if (Config.highlightDrops) {
                AABB area = player.getBoundingBox().inflate(Config.scanRadius, 6.0, Config.scanRadius);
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
                stopAutoDrive(client);
                return;
            }

            if (pauseTicks > 0) {
                pauseTicks--;
                stopAutoDrive(client);
                return;
            }

            boolean manualInput = player.isShiftKeyDown()
                    || client.options.keyDown.isDown()
                    || client.options.keyLeft.isDown()
                    || client.options.keyRight.isDown()
                    || (!autoDriving && client.options.keyJump.isDown());

            if (manualInput) {
                pauseTicks = 20;
                stopAutoDrive(client);
                return;
            }

            if (Config.pauseWhenFull && !hasSpaceForTarget(player)) {
                stopAutoDrive(client);
                if (!pausedByFull) {
                    pausedByFull = true;
                    if (fullMessageCooldown <= 0) {
                        player.sendSystemMessage(Component.literal(
                                "§c[AutoSweep] 背包已满，暂停扫田。放入箱子腾空后会自动继续。"
                        ));
                        fullMessageCooldown = 100;
                    }
                }
                return;
            }

            if (pausedByFull && hasSpaceForTarget(player)) {
                pausedByFull = false;
                player.sendSystemMessage(Component.literal("§a[AutoSweep] 背包有空位，继续扫田。"));
            }

            int currentLayer = player.blockPosition().getY() - 1;
            long now = System.currentTimeMillis();

            if (currentTarget != null) {
                double targetFeetY = currentTarget.getY() + 1.0;
                double dx = currentTarget.getX() + 0.5 - player.getX();
                double dz = currentTarget.getZ() + 0.5 - player.getZ();
                double horizSq = dx * dx + dz * dz;

                if (horizSq <= 1.15 * 1.15 && Math.abs(targetFeetY - player.getY()) <= 1.6) {
                    markVisited(currentTarget, now);
                    currentTarget = null;
                    blockedTicks = 0;
                    avoidTicks = 0;
                }
            }

            if (currentTarget == null && rescanCooldown <= 0) {
                currentTarget = findNextTarget(client, player, now, currentLayer);
                rescanCooldown = 6;
                blockedTicks = 0;
                avoidTicks = 0;
            }

            if (currentTarget == null) {
                stopAutoDrive(client);
                if (otherLayerHintCooldown <= 0) {
                    int other = countOtherLayerSites(client, player, currentLayer);
                    if (other > 0) {
                        player.sendSystemMessage(Component.literal(
                                "§e[AutoSweep] 当前层已扫完；其他层还有 §c" + other + " §e个站点，请手动换层后继续"
                        ));
                        otherLayerHintCooldown = 200;
                    }
                }
                return;
            }

            boolean colliding = player.horizontalCollision && player.onGround();
            if (colliding) {
                blockedTicks++;
                if (avoidTicks <= 0 && blockedTicks >= 4) {
                    avoidTicks = 16;
                    avoidSign = -avoidSign;
                }
                if (blockedTicks >= 28) {
                    completedRows.add(currentTarget.getZ());
                    sweepRowZ = null;
                    currentTarget = null;
                    blockedTicks = 0;
                    avoidTicks = 0;
                    rescanCooldown = 0;
                    stopAutoDrive(client);
                    return;
                }
            } else {
                blockedTicks = Math.max(0, blockedTicks - 1);
            }

            Vec3 center = Vec3.atCenterOf(currentTarget);
            double dx = center.x - player.getX();
            double dz = center.z - player.getZ();
            double horizSq = dx * dx + dz * dz;

            float baseYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
            float yawOffset = 0.0F;
            if (avoidTicks > 0) {
                avoidTicks--;
                yawOffset = 45.0F * avoidSign;
            }

            float targetYaw = baseYaw + yawOffset;
            float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
            player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -10.0F, 10.0F));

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
            currentTarget = null;
            resetSweepState();
            resetMovementState(client);
        }
        Config.save();
    }

    private static void resetSweepState() {
        sweepRowZ = null;
        sweepDir = 1;
        rowReversed = false;
        lastLayerY = Integer.MIN_VALUE;
        completedRows.clear();
    }

    private static void resetMovementState(Minecraft client) {
        blockedTicks = 0;
        avoidTicks = 0;
        stopAutoDrive(client);
    }

    private static void markVisited(BlockPos site, long now) {
        visitedBlocks.put(site, now);
        visitedBlocks.put(site.above(), now);

        if (Config.coverageRadius >= 1) {
            for (BlockPos p : BlockPos.betweenClosed(
                    site.getX() - 1, site.getY(), site.getZ() - 1,
                    site.getX() + 1, site.getY(), site.getZ() + 1)) {
                visitedBlocks.put(p.immutable(), now);
            }
        }
        if (Config.coverageRadius >= 2) {
            for (BlockPos p : BlockPos.betweenClosed(
                    site.getX() - 2, site.getY(), site.getZ() - 2,
                    site.getX() + 2, site.getY(), site.getZ() + 2)) {
                visitedBlocks.put(p.immutable(), now);
            }
        }

        if (visitedBlocks.size() > 8000) {
            visitedBlocks.entrySet().removeIf(e -> now - e.getValue() > Config.revisitCooldownMs * 2);
        }
    }

    private static BlockPos findNextTarget(Minecraft client, LocalPlayer player, long now, int currentLayer) {
        int r = (int) Config.scanRadius;
        BlockPos origin = player.blockPosition();

        if (lastLayerY != currentLayer) {
            lastLayerY = currentLayer;
            sweepRowZ = null;
            sweepDir = 1;
            rowReversed = false;
            completedRows.clear();
            currentTarget = null;
        }

        List<BlockPos> sites = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();

        for (BlockPos pos : BlockPos.betweenClosed(
                origin.getX() - r, currentLayer, origin.getZ() - r,
                origin.getX() + r, currentLayer, origin.getZ() + r)) {
            BlockState state = client.level.getBlockState(pos);
            boolean isWart = state.is(Blocks.NETHER_WART);
            boolean isSoul = state.is(Blocks.SOUL_SAND);
            if (!isWart && !isSoul) continue;

            BlockPos site = isWart ? pos.below() : pos;
            if (site.getY() != currentLayer) continue;

            BlockPos immutable = site.immutable();
            if (!seen.add(immutable)) continue;

            Long visited = visitedBlocks.get(immutable);
            if (visited != null && now - visited < Config.revisitCooldownMs) continue;

            Long skipped = skippedBlocks.get(immutable);
            if (skipped != null && now - skipped < 5000L) continue;

            double dx = immutable.getX() + 0.5 - player.getX();
            double dz = immutable.getZ() + 0.5 - player.getZ();
            if (dx * dx + dz * dz > (double) r * r) continue;

            sites.add(immutable);
        }

        if (sites.isEmpty()) {
            return null;
        }

        if (sweepRowZ == null) {
            int bestZ = sites.get(0).getZ();
            double best = Double.MAX_VALUE;
            for (BlockPos s : sites) {
                double dx = s.getX() + 0.5 - player.getX();
                double dz = s.getZ() + 0.5 - player.getZ();
                double d = dx * dx + dz * dz;
                if (d < best) {
                    best = d;
                    bestZ = s.getZ();
                }
            }
            sweepRowZ = bestZ;
            sweepDir = 1;
            rowReversed = false;
        }

        for (int guard = 0; guard < 16; guard++) {
            int rowZ = sweepRowZ;
            List<BlockPos> rowSites = new ArrayList<>();
            for (BlockPos s : sites) {
                if (s.getZ() == rowZ) rowSites.add(s);
            }

            if (rowSites.isEmpty() || completedRows.contains(rowZ)) {
                completedRows.add(rowZ);
                Integer next = pickNextRow(sites, rowZ);
                if (next == null) return null;
                sweepRowZ = next;
                sweepDir = -sweepDir;
                rowReversed = false;
                continue;
            }

            BlockPos candidate = null;
            if (sweepDir > 0) {
                double bestX = Double.MAX_VALUE;
                for (BlockPos s : rowSites) {
                    double sx = s.getX() + 0.5;
                    if (sx >= player.getX() - 0.6 && sx < bestX) {
                        bestX = sx;
                        candidate = s;
                    }
                }
            } else {
                double bestX = -Double.MAX_VALUE;
                for (BlockPos s : rowSites) {
                    double sx = s.getX() + 0.5;
                    if (sx <= player.getX() + 0.6 && sx > bestX) {
                        bestX = sx;
                        candidate = s;
                    }
                }
            }

            if (candidate != null) {
                return candidate;
            }

            if (!rowReversed) {
                sweepDir = -sweepDir;
                rowReversed = true;
                continue;
            }

            completedRows.add(rowZ);
            Integer next = pickNextRow(sites, rowZ);
            if (next == null) return null;
            sweepRowZ = next;
            sweepDir = -sweepDir;
            rowReversed = false;
        }
        return null;
    }

    private static Integer pickNextRow(List<BlockPos> sites, int fromZ) {
        int bestZ = Integer.MIN_VALUE;
        int bestDist = Integer.MAX_VALUE;
        for (BlockPos s : sites) {
            int z = s.getZ();
            if (completedRows.contains(z)) continue;
            int d = Math.abs(z - fromZ);
            if (d < bestDist) {
                bestDist = d;
                bestZ = z;
            }
        }
        return bestDist == Integer.MAX_VALUE ? null : bestZ;
    }

    private static int countOtherLayerSites(Minecraft client, LocalPlayer player, int currentLayer) {
        int r = (int) Config.scanRadius;
        BlockPos origin = player.blockPosition();
        Set<BlockPos> sites = new HashSet<>();

        for (BlockPos pos : BlockPos.betweenClosed(
                origin.getX() - r, currentLayer - 6, origin.getZ() - r,
                origin.getX() + r, currentLayer + 8, origin.getZ() + r)) {
            BlockState state = client.level.getBlockState(pos);
            if (state.is(Blocks.NETHER_WART)) {
                sites.add(pos.below().immutable());
            } else if (state.is(Blocks.SOUL_SAND)) {
                sites.add(pos.immutable());
            }
        }

        int count = 0;
        for (BlockPos s : sites) {
            if (s.getY() == currentLayer) continue;
            Long visited = visitedBlocks.get(s);
            if (visited != null) continue;
            count++;
        }
        return count;
    }

    private static boolean hasSpaceForTarget(LocalPlayer player) {
        var inventory = player.getInventory();
        int size = Math.min(inventory.getContainerSize(), 36);
        for (int i = 0; i < size; i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) return true;
            if (stack.is(Items.NETHER_WART) && stack.getCount() < stack.getMaxStackSize()) {
                return true;
            }
        }
        return false;
    }

    private static void releaseForward(Minecraft client) {
        if (autoDriving) {
            client.options.keyUp.setDown(false);
            client.options.keySprint.setDown(false);
            client.options.keyJump.setDown(false);
            autoDriving = false;
        }
    }

    private static void stopAutoDrive(Minecraft client) {
        releaseForward(client);
    }

    public static class Config {
        public static boolean enabled = false;
        public static double scanRadius = 20.0;
        public static int coverageRadius = 0;
        public static long revisitCooldownMs = 15000L;
        public static boolean onlyNetherWart = true;
        public static boolean pauseWhenFull = true;
        public static boolean highlightDrops = true;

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
                scanRadius = Double.parseDouble(prop.getProperty("scanRadius", "20.0"));
                coverageRadius = Integer.parseInt(prop.getProperty("coverageRadius", "0"));
                revisitCooldownMs = Long.parseLong(prop.getProperty("revisitCooldownMs", "15000"));
                onlyNetherWart = Boolean.parseBoolean(prop.getProperty("onlyNetherWart", "true"));
                pauseWhenFull = Boolean.parseBoolean(prop.getProperty("pauseWhenFull", "true"));
                highlightDrops = Boolean.parseBoolean(prop.getProperty("highlightDrops", "true"));
            } catch (Exception ignored) {
            }
        }

        public static void save() {
            Path p = path();
            Properties prop = new Properties();
            prop.setProperty("enabled", String.valueOf(enabled));
            prop.setProperty("scanRadius", String.valueOf(scanRadius));
            prop.setProperty("coverageRadius", String.valueOf(coverageRadius));
            prop.setProperty("revisitCooldownMs", String.valueOf(revisitCooldownMs));
            prop.setProperty("onlyNetherWart", String.valueOf(onlyNetherWart));
            prop.setProperty("pauseWhenFull", String.valueOf(pauseWhenFull));
            prop.setProperty("highlightDrops", String.valueOf(highlightDrops));
            try {
                Files.createDirectories(p.getParent());
                try (OutputStream out = Files.newOutputStream(p)) {
                    prop.store(out, "AutoSweep Config");
                }
            } catch (Exception ignored) {
            }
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
                    Component.literal("扫田拾取: " + (Config.enabled ? "§a开启" : "§c关闭")),
                    b -> {
                        Config.enabled = !Config.enabled;
                        if (!Config.enabled) {
                            pausedByFull = false;
                            currentTarget = null;
                            resetSweepState();
                            resetMovementState(Minecraft.getInstance());
                        }
                        Config.save();
                        b.setMessage(Component.literal("扫田拾取: " + (Config.enabled ? "§a开启" : "§c关闭")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("扫描半径: " + (int) Config.scanRadius + " 格"),
                    b -> {
                        if (Config.scanRadius < 32) {
                            Config.scanRadius += 4;
                        } else {
                            Config.scanRadius = 8;
                        }
                        Config.save();
                        b.setMessage(Component.literal("扫描半径: " + (int) Config.scanRadius + " 格"));
                    }
            ).bounds(cx - 110, y + 24, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("覆盖半径: " + Config.coverageRadius + " 格"),
                    b -> {
                        Config.coverageRadius = (Config.coverageRadius + 1) % 3;
                        Config.save();
                        b.setMessage(Component.literal("覆盖半径: " + Config.coverageRadius + " 格"));
                    }
            ).bounds(cx - 110, y + 48, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("满包自动暂停: " + (Config.pauseWhenFull ? "§a开" : "§c关")),
                    b -> {
                        Config.pauseWhenFull = !Config.pauseWhenFull;
                        Config.save();
                        b.setMessage(Component.literal("满包自动暂停: " + (Config.pauseWhenFull ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 72, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("高亮可见掉落物: " + (Config.highlightDrops ? "§a开" : "§c关")),
                    b -> {
                        Config.highlightDrops = !Config.highlightDrops;
                        Config.save();
                        b.setMessage(Component.literal("高亮可见掉落物: " + (Config.highlightDrops ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 96, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("重置已扫记录（重扫当前层）"),
                    b -> {
                        visitedBlocks.clear();
                        skippedBlocks.clear();
                        currentTarget = null;
                        resetSweepState();
                        b.setMessage(Component.literal("§a已重置，将重扫当前层"));
                    }
            ).bounds(cx - 110, y + 126, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("完成"),
                    b -> this.onClose()
            ).bounds(cx - 110, y + 160, 220, 20).build());
        }
    }
}
