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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

public class AutoSweepClient implements ClientModInitializer {
    private static boolean autoDriving = false;
    private static int pauseTicks = 0;
    private static boolean pausedByFull = false;
    private static int fullMessageCooldown = 0;

    private static BlockPos currentTarget = null;
    private static int rescanCooldown = 0;
    private static int targetTicks = 0;
    private static int blockedTicks = 0;
    private static int avoidTicks = 0;
    private static int avoidSign = 1;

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
                        Component.literal("§a[AutoSweep] 1.4.1 修复前进冲突版已加载！G 开关 / O 设置")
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
                                    resetMovementState(Minecraft.getInstance());
                                    Config.save();
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 扫田关闭"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("reset").executes(context -> {
                                    visitedBlocks.clear();
                                    skippedBlocks.clear();
                                    currentTarget = null;
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 已清除已扫记录，将重新扫死角"));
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

            // 玩家手动操作时暂停，让路，绝对不清空玩家按住的键
            boolean manualInput = player.isShiftKeyDown()
                    || client.options.keyDown.isDown()
                    || client.options.keyLeft.isDown()
                    || client.options.keyRight.isDown()
                    || (!autoDriving && client.options.keyUp.isDown())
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

            long now = System.currentTimeMillis();

            if (currentTarget != null) {
                Vec3 center = Vec3.atCenterOf(currentTarget);
                double dx = center.x - player.getX();
                double dz = center.z - player.getZ();
                double horizSq = dx * dx + dz * dz;

                if (horizSq <= 1.35 * 1.35 && Math.abs(center.y - player.getY()) <= 2.5) {
                    markVisited(currentTarget, now);
                    currentTarget = null;
                    targetTicks = 0;
                    blockedTicks = 0;
                    avoidTicks = 0;
                }
            }

            if (currentTarget == null && rescanCooldown <= 0) {
                currentTarget = findNextFieldBlock(client, player, now);
                rescanCooldown = 8;
                targetTicks = 0;
                blockedTicks = 0;
                avoidTicks = 0;
            }

            if (currentTarget == null) {
                stopAutoDrive(client);
                return;
            }

            targetTicks++;

            boolean colliding = player.horizontalCollision && player.onGround();
            if (colliding) {
                blockedTicks++;
                if (avoidTicks <= 0 && blockedTicks >= 3) {
                    avoidTicks = 28;
                    avoidSign = -avoidSign;
                    blockedTicks = 0;
                }
            } else {
                blockedTicks = Math.max(0, blockedTicks - 1);
            }

            if (targetTicks > 220 || blockedTicks > 55) {
                skippedBlocks.put(currentTarget, now);
                currentTarget = null;
                targetTicks = 0;
                blockedTicks = 0;
                avoidTicks = 0;
                rescanCooldown = 0;
                stopAutoDrive(client);
                return;
            }

            Vec3 center = Vec3.atCenterOf(currentTarget);
            double dx = center.x - player.getX();
            double dz = center.z - player.getZ();
            double horizSq = dx * dx + dz * dz;

            float baseYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
            float yawOffset = 0.0F;
            if (avoidTicks > 0) {
                avoidTicks--;
                yawOffset = 65.0F * avoidSign;
            }

            float targetYaw = baseYaw + yawOffset;
            float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
            player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -24.0F, 24.0F));

            float targetPitch = horizSq > 4.0 ? 24.0F : 38.0F;
            player.setXRot(player.getXRot() + Mth.clamp(targetPitch - player.getXRot(), -12.0F, 12.0F));

            client.options.keyUp.setDown(true);
            client.options.keySprint.setDown(true);
            autoDriving = true;

            boolean onSoulSand = client.level.getBlockState(player.blockPosition().below()).is(Blocks.SOUL_SAND);
            boolean shouldHop = Config.autoJump
                    && player.onGround()
                    && onSoulSand
                    && !colliding
                    && avoidTicks <= 0
                    && !player.horizontalCollision;

            client.options.keyJump.setDown(shouldHop);
        });
    }

    private static void toggleEnabled(Minecraft client) {
        Config.enabled = !Config.enabled;
        if (!Config.enabled) {
            pausedByFull = false;
            currentTarget = null;
            resetMovementState(client);
        }
        Config.save();
    }

    private static void resetMovementState(Minecraft client) {
        targetTicks = 0;
        blockedTicks = 0;
        avoidTicks = 0;
        stopAutoDrive(client);
    }

    private static void markVisited(BlockPos center, long now) {
        visitedBlocks.put(center, now);

        if (Config.coverageRadius >= 1) {
            for (BlockPos p : BlockPos.betweenClosed(
                    center.getX() - 1, center.getY(), center.getZ() - 1,
                    center.getX() + 1, center.getY(), center.getZ() + 1)) {
                visitedBlocks.put(p.immutable(), now);
            }
        }
        if (Config.coverageRadius >= 2) {
            for (BlockPos p : BlockPos.betweenClosed(
                    center.getX() - 2, center.getY(), center.getZ() - 2,
                    center.getX() + 2, center.getY(), center.getZ() + 2)) {
                visitedBlocks.put(p.immutable(), now);
            }
        }

        if (visitedBlocks.size() > 6000) {
            visitedBlocks.entrySet().removeIf(e -> now - e.getValue() > Config.revisitCooldownMs * 2);
        }
    }

    private static BlockPos findNextFieldBlock(Minecraft client, LocalPlayer player, long now) {
        int r = (int) Config.scanRadius;
        BlockPos origin = player.blockPosition();
        int minY = origin.getY() - 3;
        int maxY = origin.getY() + 2;

        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;

        for (BlockPos pos : BlockPos.betweenClosed(
                origin.getX() - r, minY, origin.getZ() - r,
                origin.getX() + r, maxY, origin.getZ() + r)) {
            BlockState state = client.level.getBlockState(pos);
            if (!state.is(Blocks.NETHER_WART) && !state.is(Blocks.SOUL_SAND)) continue;

            BlockPos immutable = pos.immutable();

            Long visited = visitedBlocks.get(immutable);
            if (visited != null && now - visited < Config.revisitCooldownMs) continue;

            Long skipped = skippedBlocks.get(immutable);
            if (skipped != null && now - skipped < 5000L) continue;

            Vec3 center = Vec3.atCenterOf(immutable);
            double dx = center.x - player.getX();
            double dz = center.z - player.getZ();
            double horizSq = dx * dx + dz * dz;

            if (horizSq > (double) r * r) continue;

            if (horizSq <= 1.35 * 1.35 && Math.abs(center.y - player.getY()) <= 2.5) {
                markVisited(immutable, now);
                continue;
            }

            double score = horizSq + Math.abs(center.y - player.getY()) * 5.0;
            if (score < bestScore) {
                bestScore = score;
                best = immutable;
            }
        }
        return best;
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

    // 只释放模组自己按下的键，不碰玩家手动前进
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
        public static boolean autoJump = true;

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
                autoJump = Boolean.parseBoolean(prop.getProperty("autoJump", "true"));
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
            prop.setProperty("autoJump", String.valueOf(autoJump));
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
                    Component.literal("灵魂沙小跳加速: " + (Config.autoJump ? "§a开" : "§c关")),
                    b -> {
                        Config.autoJump = !Config.autoJump;
                        Config.save();
                        b.setMessage(Component.literal("灵魂沙小跳加速: " + (Config.autoJump ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 72, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("满包自动暂停: " + (Config.pauseWhenFull ? "§a开" : "§c关")),
                    b -> {
                        Config.pauseWhenFull = !Config.pauseWhenFull;
                        Config.save();
                        b.setMessage(Component.literal("满包自动暂停: " + (Config.pauseWhenFull ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 96, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("高亮可见掉落物: " + (Config.highlightDrops ? "§a开" : "§c关")),
                    b -> {
                        Config.highlightDrops = !Config.highlightDrops;
                        Config.save();
                        b.setMessage(Component.literal("高亮可见掉落物: " + (Config.highlightDrops ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y + 120, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("重置已扫记录（重扫死角）"),
                    b -> {
                        visitedBlocks.clear();
                        skippedBlocks.clear();
                        currentTarget = null;
                        targetTicks = 0;
                        blockedTicks = 0;
                        avoidTicks = 0;
                        b.setMessage(Component.literal("§a已重置，将重新扫全田死角"));
                    }
            ).bounds(cx - 110, y + 150, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("完成"),
                    b -> this.onClose()
            ).bounds(cx - 110, y + 184, 220, 20).build());
        }
    }
}
