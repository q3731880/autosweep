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
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.ItemTags;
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
import java.util.Comparator;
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
    private static int messageCooldown = 0;

    private static KeyMapping toggleKey;
    private static KeyMapping settingsKey;
    private static KeyMapping pos1Key;
    private static KeyMapping pos2Key;
    private static KeyMapping resetKey;
    private static KeyMapping mineKey;

    private static SweepPlan plan = null;
    private static BlockPos currentTarget = null;
    private static int blockedTicks = 0;
    private static int avoidTicks = 0;
    private static int avoidSign = 1;

    private static Vec3 resumePos = null;
    private static boolean autoEating = false;

    private static BlockPos mineTarget = null;
    private static BlockPos lastMineBlock = null;
    private static int mineCooldown = 0;
    private static int mineMessageCooldown = 0;

    private static boolean strafeLeft = false;
    private static boolean strafeRight = false;

    private static class Row {
        final int rowCoord;
        final List<BlockPos> sites = new ArrayList<>();
        Row(int rowCoord) {
            this.rowCoord = rowCoord;
        }
    }

    private static class SweepPlan {
        int layerY;
        int axis;
        int dir = 1;
        int rowIndex = 0;
        boolean finished = false;
        int x1, y1, z1, x2, y2, z2;
        final List<Row> rows = new ArrayList<>();
        final Set<BlockPos> visited = new HashSet<>();

        boolean matchesSelection() {
            return x1 == Config.x1 && y1 == Config.y1 && z1 == Config.z1
                    && x2 == Config.x2 && y2 == Config.y2 && z2 == Config.z2;
        }
    }

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer("autosweep")
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("2.3.0");
    }

    @Override
    public void onInitializeClient() {
        Config.load();

        InputConstants.Key keyG = InputConstants.getKey("key.keyboard.g");
        InputConstants.Key keyO = InputConstants.getKey("key.keyboard.o");
        InputConstants.Key keyV = InputConstants.getKey("key.keyboard.v");
        InputConstants.Key keyB = InputConstants.getKey("key.keyboard.b");
        InputConstants.Key keyR = InputConstants.getKey("key.keyboard.r");
        InputConstants.Key keyM = InputConstants.getKey("key.keyboard.m");

        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autosweep.toggle", keyG.getType(), keyG.getValue(), KeyMapping.Category.GAMEPLAY));
        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autosweep.settings", keyO.getType(), keyO.getValue(), KeyMapping.Category.GAMEPLAY));
        pos1Key = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autosweep.pos1", keyV.getType(), keyV.getValue(), KeyMapping.Category.GAMEPLAY));
        pos2Key = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autosweep.pos2", keyB.getType(), keyB.getValue(), KeyMapping.Category.GAMEPLAY));
        resetKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autosweep.reset", keyR.getType(), keyR.getValue(), KeyMapping.Category.GAMEPLAY));
        mineKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autosweep.mine", keyM.getType(), keyM.getValue(), KeyMapping.Category.GAMEPLAY));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (client.player != null) {
                String sel = Config.hasSelection()
                        ? "§a选区 (" + Config.x1 + "," + Config.z1 + ")→(" + Config.x2 + "," + Config.z2 + ")"
                        : "§e未设选区(V角1/B角2)";
                client.player.sendSystemMessage(Component.literal(
                        "§a[AutoSweep] v" + modVersion() + " 加载成功！G扫田/O设置/V1/B2/R重置/M挖矿开关；" + sel));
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
                                    Config.forceAlongX = true;
                                    pauseTicks = 0;
                                    Config.save();
                                    plan = null;
                                    currentTarget = null;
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
                                    setPos1(Minecraft.getInstance());
                                    return 1;
                                }))
                                .then(ClientCommands.literal("pos2").executes(context -> {
                                    setPos2(Minecraft.getInstance());
                                    return 1;
                                }))
                                .then(ClientCommands.literal("clear").executes(context -> {
                                    Config.clearSelection();
                                    plan = null;
                                    currentTarget = null;
                                    context.getSource().sendFeedback(Component.literal("§a已清除选区"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("reset").executes(context -> {
                                    plan = null;
                                    currentTarget = null;
                                    resumePos = null;
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 已重置扫田进度"));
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
            if (mineCooldown > 0) mineCooldown--;
            if (mineMessageCooldown > 0) mineMessageCooldown--;

            if (client.gui.screen() == null) {
                if (toggleKey != null) {
                    while (toggleKey.consumeClick()) {
                        toggleEnabled(client);
                        player.sendSystemMessage(Component.literal(
                                "§a[AutoSweep] 扫田 -> " + (Config.enabled ? "§a开启" : "§c关闭")));
                    }
                }
                if (settingsKey != null) {
                    while (settingsKey.consumeClick()) {
                        client.gui.setScreen(new ConfigScreen());
                    }
                }
                if (pos1Key != null) {
                    while (pos1Key.consumeClick()) setPos1(client);
                }
                if (pos2Key != null) {
                    while (pos2Key.consumeClick()) setPos2(client);
                }
                if (resetKey != null) {
                    while (resetKey.consumeClick()) {
                        plan = null;
                        currentTarget = null;
                        resumePos = null;
                        player.sendSystemMessage(Component.literal("§a[AutoSweep] 已重置本层扫田进度"));
                    }
                }
                if (mineKey != null) {
                    while (mineKey.consumeClick()) {
                        Config.mineEnabled = !Config.mineEnabled;
                        if (!Config.mineEnabled) {
                            stopAutoMine(client);
                        } else {
                            mineTarget = null;
                            blockedTicks = 0;
                            avoidTicks = 0;
                        }
                        Config.save();
                        player.sendSystemMessage(Component.literal(
                                "§a[AutoSweep] 自动挖矿 -> " + (Config.mineEnabled ? "§a开启" : "§c关闭")));
                    }
                }
            }

            if (client.gui.screen() != null || player.isSpectator() || player.isDeadOrDying()) {
                stopMoving(client);
                stopAutoMine(client);
                return;
            }

            if (Config.highlightDrops) {
                AABB area = player.getBoundingBox().inflate(14, 6, 14);
                List<ItemEntity> items = client.level.getEntitiesOfClass(
                        ItemEntity.class, area,
                        item -> item.isAlive()
                                && !item.getItem().isEmpty()
                                && (!Config.onlyNetherWart || item.getItem().is(Items.NETHER_WART)));
                for (ItemEntity item : items) {
                    item.setGlowingTag(true);
                    double d = Math.sqrt(item.distanceToSqr(player));
                    item.setCustomName(Component.literal("§e地狱疣 §7" + String.format("%.1f", d) + "m"));
                    item.setCustomNameVisible(true);
                }
            }

            handleAutoEat(client, player);

            if (Config.mineEnabled) {
                handleAutoMine(client, player);
                return;
            } else {
                stopAutoMine(client);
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
                pauseTicks = 10;
                stopMoving(client);
                return;
            }

            if (!hasSpace(player)) {
                if (resumePos == null) {
                    resumePos = player.position();
                    if (messageCooldown <= 0) {
                        player.sendSystemMessage(Component.literal(
                                "§c[AutoSweep] 背包已满，已记录断点 "
                                        + String.format("%.1f,%.1f,%.1f", resumePos.x, resumePos.y, resumePos.z)
                                        + "。放入箱子腾空后自动回到断点继续。"));
                        messageCooldown = 80;
                    }
                }
                stopMoving(client);
                return;
            }

            if (resumePos != null) {
                double dSq = player.position().distanceToSqr(resumePos);
                if (dSq > 2.25) {
                    faceToward(player, resumePos.x - player.getX(), resumePos.y - player.getY(), resumePos.z - player.getZ());
                    client.options.keyUp.setDown(true);
                    client.options.keySprint.setDown(player.getFoodData().getFoodLevel() > 6);
                    client.options.keyJump.setDown(false);
                    autoDriving = true;
                    return;
                } else {
                    resumePos = null;
                    player.sendSystemMessage(Component.literal("§a[AutoSweep] 已回到断点，继续扫田。"));
                    plan = null;
                    currentTarget = null;
                }
            }

            if (!Config.hasSelection()) {
                stopMoving(client);
                if (messageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal(
                            "§c[AutoSweep] 还没选区：站田角按 V 设角点1、B 设角点2"));
                    messageCooldown = 100;
                }
                return;
            }

            if (isInClimbable(client, player)) {
                stopMoving(client);
                pauseTicks = 5;
                return;
            }
            if (isClimbableAhead(client, player) && avoidTicks <= 0) {
                avoidTicks = 18;
                avoidSign = -avoidSign;
            }

            int layerY = resolveLayerY(client, player.blockPosition());
            if (!selectionHasLayer(client, layerY)) {
                stopMoving(client);
                if (messageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal(
                            "§c[AutoSweep] 选区内当前层没找到灵魂沙/地狱疣，按 V/B 重新设置两角"));
                    messageCooldown = 100;
                }
                return;
            }

            if (plan == null || plan.layerY != layerY || !plan.matchesSelection()) {
                plan = buildPlan(client, player, layerY);
                currentTarget = null;
                blockedTicks = 0;
                avoidTicks = 0;
                if (plan == null || plan.rows.isEmpty()) {
                    stopMoving(client);
                    if (messageCooldown <= 0) {
                        player.sendSystemMessage(Component.literal("§c[AutoSweep] 这一层没有可扫站点。"));
                        messageCooldown = 100;
                    }
                    return;
                }
            }

            if (plan.finished) {
                stopMoving(client);
                if (messageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal("§a[AutoSweep] 本层扫完。换层后会自动按新层继续。"));
                    messageCooldown = 100;
                }
                return;
            }

            if (currentTarget == null) {
                currentTarget = pickStrictNextTarget(player);
                if (currentTarget == null) {
                    plan.finished = true;
                    stopMoving(client);
                    return;
                }
                if (messageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal(
                            "§a[AutoSweep] 第" + (plan.rowIndex + 1) + "排 目标: "
                                    + currentTarget.getX() + "," + currentTarget.getY() + "," + currentTarget.getZ()));
                    messageCooldown = 30;
                }
            }

            Vec3 center = Vec3.atCenterOf(currentTarget);
            double dx = center.x - player.getX();
            double dz = center.z - player.getZ();
            double horizSq = dx * dx + dz * dz;
            double targetFeetY = currentTarget.getY() + 1.0;

            boolean near = horizSq <= 1.45 * 1.45 && Math.abs(targetFeetY - player.getY()) <= 2.0;
            boolean passed = isPassedTarget(player, currentTarget);

            if (near || passed) {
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
                yawOffset = 45.0F * avoidSign;
            }
            float targetYaw = baseYaw + yawOffset;
            float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
            player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -8.0F, 8.0F));

            float targetPitch = Config.targetPitch;
            player.setXRot(player.getXRot() + Mth.clamp(targetPitch - player.getXRot(), -2.0F, 2.0F));

            client.options.keyUp.setDown(true);
            client.options.keySprint.setDown(player.getFoodData().getFoodLevel() > 6);
            client.options.keyJump.setDown(false);
            autoDriving = true;
        });
    }

    private static void handleAutoEat(Minecraft client, LocalPlayer player) {
        if (player.getFoodData().getFoodLevel() < 18) {
            ItemStack off = player.getOffhandItem();
            if (!off.isEmpty() && off.has(DataComponents.FOOD)) {
                client.options.keyUse.setDown(true);
                autoEating = true;
                return;
            }
        }
        if (autoEating) {
            client.options.keyUse.setDown(false);
            autoEating = false;
        }
    }

    private static void handleAutoMine(Minecraft client, LocalPlayer player) {
        ItemStack main = player.getMainHandItem();
        if (!main.is(ItemTags.PICKAXES)) {
            stopMoving(client);
            stopAutoMine(client);
            if (mineMessageCooldown <= 0) {
                player.sendSystemMessage(Component.literal("§c[AutoSweep] 自动挖矿需要主手拿镐子。"));
                mineMessageCooldown = 100;
            }
            return;
        }

        if (client.gameMode == null) return;

        int r = (int) Config.scanRadius;
        BlockPos origin = player.blockPosition();

        if (mineTarget != null && (!isMineTarget(client.level.getBlockState(mineTarget))
                || mineTarget.distSqr(origin) > (double) r * r)) {
            stopAutoMine(client);
        }

        if (mineTarget == null) {
            mineTarget = findNearestMineTarget(client, player, origin, r);
            if (mineTarget == null) {
                stopMoving(client);
                stopAutoMine(client);
                if (mineMessageCooldown <= 0) {
                    player.sendSystemMessage(Component.literal("§e[AutoSweep] 附近没找到可选矿物（按O检查矿物选择）。"));
                    mineMessageCooldown = 80;
                }
                return;
            }
            if (mineMessageCooldown <= 0) {
                player.sendSystemMessage(Component.literal(
                        "§a[AutoSweep] 挖矿目标: " + mineTarget.getX() + "," + mineTarget.getY() + "," + mineTarget.getZ()));
                mineMessageCooldown = 40;
            }
        }

        Vec3 center = Vec3.atCenterOf(mineTarget);
        double dx = center.x - player.getX();
        double dy = center.y - (player.getY() + player.getEyeHeight());
        double dz = center.z - player.getZ();
        double dist = Math.sqrt(player.distanceToSqr(center));

        faceToward(player, dx, dy, dz);

        if (dist > 4.2) {
            stopAutoMine(client);
            client.options.keyUp.setDown(true);
            client.options.keySprint.setDown(player.getFoodData().getFoodLevel() > 6);
            client.options.keyJump.setDown(false);
            autoDriving = true;

            if (player.horizontalCollision && player.onGround()) {
                blockedTicks++;
                if (avoidTicks <= 0 && blockedTicks >= 6) {
                    avoidTicks = 18;
                    avoidSign = -avoidSign;
                    blockedTicks = 0;
                }
            } else {
                blockedTicks = Math.max(0, blockedTicks - 1);
            }
            if (avoidTicks > 0) {
                avoidTicks--;
                setStrafe(client, avoidSign);
            } else {
                clearStrafe(client);
            }
        } else {
            stopMoving(client);
            clearStrafe(client);

            Direction dir = calculateDirection(center, player);
            if (!mineTarget.equals(lastMineBlock)) {
                client.gameMode.stopDestroyBlock();
                client.gameMode.startDestroyBlock(mineTarget, dir);
                lastMineBlock = mineTarget.immutable();
            } else {
                client.gameMode.continueDestroyBlock(mineTarget, dir);
            }
        }
    }

    private static Direction calculateDirection(Vec3 center, LocalPlayer player) {
        double eyeY = player.getY() + player.getEyeHeight();
        double dx = center.x - player.getX();
        double dy = center.y - eyeY;
        double dz = center.z - player.getZ();
        double ax = Math.abs(dx);
        double ay = Math.abs(dy);
        double az = Math.abs(dz);
        if (ax >= ay && ax >= az) return dx > 0 ? Direction.EAST : Direction.WEST;
        if (az >= ax && az >= ay) return dz > 0 ? Direction.SOUTH : Direction.NORTH;
        return dy > 0 ? Direction.UP : Direction.DOWN;
    }

    private static boolean isMineTarget(BlockState st) {
        String path = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();

        if (Config.mineOre) {
            if (path.equals("ancient_debris") || path.contains("_ore")) return true;
        }
        if (Config.mineStone) {
            if (path.equals("stone") || path.equals("cobblestone")
                    || path.equals("deepslate") || path.equals("cobbled_deepslate")) return true;
        }
        if (Config.mineTuff && path.equals("tuff")) return true;
        if (Config.mineNetherrack && path.equals("netherrack")) return true;
        if (Config.mineEndStone && path.equals("end_stone")) return true;

        return false;
    }

    private static BlockPos findNearestMineTarget(Minecraft client, LocalPlayer player, BlockPos origin, int r) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(
                origin.getX() - r, origin.getY() - 5, origin.getZ() - r,
                origin.getX() + r, origin.getY() + 5, origin.getZ() + r)) {
            BlockState st = client.level.getBlockState(pos);
            if (!isMineTarget(st)) continue;
            double d = player.distanceToSqr(Vec3.atCenterOf(pos));
            if (d < bestDist) {
                bestDist = d;
                best = pos.immutable();
            }
        }
        return best;
    }

    private static void stopAutoMine(Minecraft client) {
        if (client.gameMode != null && lastMineBlock != null) {
            client.gameMode.stopDestroyBlock();
        }
        lastMineBlock = null;
        mineTarget = null;
    }

    private static void setStrafe(Minecraft client, int dir) {
        clearStrafe(client);
        if (dir > 0) {
            client.options.keyRight.setDown(true);
            strafeRight = true;
        } else {
            client.options.keyLeft.setDown(true);
            strafeLeft = true;
        }
    }

    private static void clearStrafe(Minecraft client) {
        if (strafeLeft) {
            client.options.keyLeft.setDown(false);
            strafeLeft = false;
        }
        if (strafeRight) {
            client.options.keyRight.setDown(false);
            strafeRight = false;
        }
    }

    private static void faceToward(LocalPlayer player, double dx, double dy, double dz) {
        double horizSq = dx * dx + dz * dz;
        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
        float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
        player.setYRot(player.getYRot() + Mth.clamp(deltaYaw, -8.0F, 8.0F));

        if (horizSq > 0.01) {
            float targetPitch = (float) (-(Math.toDegrees(Math.atan2(dy, Math.sqrt(horizSq)))));
            player.setXRot(player.getXRot() + Mth.clamp(targetPitch - player.getXRot(), -2.0F, 2.0F));
        }
    }

    private static boolean isPassedTarget(LocalPlayer player, BlockPos target) {
        if (plan == null) return false;
        double pCoord = (plan.axis == 0) ? player.getX() : player.getZ();
        double tCoord = (plan.axis == 0) ? target.getX() + 0.5 : target.getZ() + 0.5;
        return (pCoord - tCoord) * plan.dir > 1.6;
    }

    private static BlockPos pickStrictNextTarget(LocalPlayer player) {
        if (plan == null) return null;

        while (plan.rowIndex < plan.rows.size()) {
            Row row = plan.rows.get(plan.rowIndex);

            for (BlockPos s : row.sites) {
                if (plan.visited.contains(s)) continue;
                if (isBehindInRow(player, s)) plan.visited.add(s);
            }

            BlockPos nextInRow = null;
            if (plan.dir > 0) {
                for (BlockPos s : row.sites) {
                    if (plan.visited.contains(s)) continue;
                    nextInRow = s;
                    break;
                }
            } else {
                for (int i = row.sites.size() - 1; i >= 0; i--) {
                    BlockPos s = row.sites.get(i);
                    if (plan.visited.contains(s)) continue;
                    nextInRow = s;
                    break;
                }
            }

            if (nextInRow != null) return nextInRow;

            plan.rowIndex++;
            plan.dir = -plan.dir;
        }

        plan.finished = true;
        return null;
    }

    private static boolean isBehindInRow(LocalPlayer player, BlockPos s) {
        if (plan == null) return false;
        double pCoord = (plan.axis == 0) ? player.getX() : player.getZ();
        double sCoord = (plan.axis == 0) ? s.getX() + 0.5 : s.getZ() + 0.5;
        return (pCoord - sCoord) * plan.dir > 1.35;
    }

    private static void setPos1(Minecraft client) {
        if (client.player == null || client.level == null) return;
        BlockPos p = client.player.blockPosition();
        int layerY = resolveLayerY(client, p);
        Config.x1 = p.getX();
        Config.y1 = layerY;
        Config.z1 = p.getZ();
        Config.manualSelection = true;
        Config.save();
        plan = null;
        currentTarget = null;
        resumePos = null;
        client.player.sendSystemMessage(Component.literal(
                "§a[AutoSweep] 角点1: " + Config.x1 + "," + Config.y1 + "," + Config.z1));
    }

    private static void setPos2(Minecraft client) {
        if (client.player == null || client.level == null) return;
        BlockPos p = client.player.blockPosition();
        int layerY = resolveLayerY(client, p);
        Config.x2 = p.getX();
        Config.y2 = layerY;
        Config.z2 = p.getZ();
        Config.manualSelection = true;
        Config.forceAlongX = true;
        Config.enabled = true;
        Config.save();
        plan = null;
        currentTarget = null;
        resumePos = null;
        client.player.sendSystemMessage(Component.literal(
                "§a[AutoSweep] 角点2: " + Config.x2 + "," + Config.y2 + "," + Config.z2 + " §b→ 已自动从X轴开始扫田"));
    }

    private static int resolveLayerY(Minecraft client, BlockPos p) {
        if (client.level == null) return p.getY() - 1;
        BlockState feet = client.level.getBlockState(p);
        if (feet.is(Blocks.SOUL_SAND)) return p.getY();
        if (feet.is(Blocks.NETHER_WART)) return p.getY() - 1;
        BlockState below = client.level.getBlockState(p.below());
        if (below.is(Blocks.SOUL_SAND)) return p.getY() - 1;
        if (below.is(Blocks.NETHER_WART)) return p.getY() - 2;
        return p.getY() - 1;
    }

    private static boolean selectionHasLayer(Minecraft client, int layerY) {
        int minX = Math.min(Config.x1, Config.x2);
        int maxX = Math.max(Config.x1, Config.x2);
        int minZ = Math.min(Config.z1, Config.z2);
        int maxZ = Math.max(Config.z1, Config.z2);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                BlockState st = client.level.getBlockState(new BlockPos(x, layerY, z));
                if (st.is(Blocks.SOUL_SAND) || st.is(Blocks.NETHER_WART)) return true;
            }
        }
        return false;
    }

    private static boolean isInClimbable(Minecraft client, LocalPlayer player) {
        BlockPos p = player.blockPosition();
        return isClimbableBlock(client.level.getBlockState(p))
                || isClimbableBlock(client.level.getBlockState(p.above()));
    }

    private static boolean isClimbableAhead(Minecraft client, LocalPlayer player) {
        BlockPos ahead = player.blockPosition().relative(player.getDirection());
        return isClimbableBlock(client.level.getBlockState(ahead))
                || isClimbableBlock(client.level.getBlockState(ahead.above()));
    }

    private static boolean isClimbableBlock(BlockState st) {
        return st.is(Blocks.LADDER) || st.is(Blocks.VINE) || st.is(Blocks.SCAFFOLDING);
    }

    private static void toggleEnabled(Minecraft client) {
        Config.enabled = !Config.enabled;
        if (!Config.enabled) {
            pausedByFull = false;
            resetSweep(client);
        } else {
            pauseTicks = 0;
            plan = null;
            currentTarget = null;
        }
        Config.save();
    }

    private static void resetSweep(Minecraft client) {
        plan = null;
        currentTarget = null;
        resumePos = null;
        blockedTicks = 0;
        avoidTicks = 0;
        pauseTicks = 0;
        stopMoving(client);
    }

    private static void stopMoving(Minecraft client) {
        if (autoDriving) {
            client.options.keyUp.setDown(false);
            client.options.keySprint.setDown(false);
            client.options.keyJump.setDown(false);
        }
        clearStrafe(client);
        autoDriving = false;
    }

    private static SweepPlan buildPlan(Minecraft client, LocalPlayer player, int layerY) {
        int minX = Math.min(Config.x1, Config.x2);
        int maxX = Math.max(Config.x1, Config.x2);
        int minZ = Math.min(Config.z1, Config.z2);
        int maxZ = Math.max(Config.z1, Config.z2);

        boolean alongX = Config.forceAlongX;

        SweepPlan p = new SweepPlan();
        p.layerY = layerY;
        p.axis = alongX ? 0 : 1;
        p.x1 = Config.x1; p.y1 = Config.y1; p.z1 = Config.z1;
        p.x2 = Config.x2; p.y2 = Config.y2; p.z2 = Config.z2;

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

    private static boolean hasSpace(LocalPlayer player) {
        var inv = player.getInventory();
        int size = Math.min(inv.getContainerSize(), 36);
        for (int i = 0; i < size; i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) return true;
            if (stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    public static class Config {
        public static boolean enabled = false;
        public static boolean manualSelection = false;
        public static int x1 = 0, y1 = 0, z1 = 0, x2 = 0, y2 = 0, z2 = 0;
        public static double scanRadius = 16.0;
        public static boolean pauseWhenFull = true;
        public static boolean highlightDrops = true;
        public static boolean onlyNetherWart = true;
        public static boolean forceAlongX = true;
        public static float targetPitch = 26.0F;
        public static boolean mineEnabled = false;
        public static boolean mineOre = true;
        public static boolean mineStone = true;
        public static boolean mineTuff = true;
        public static boolean mineNetherrack = false;
        public static boolean mineEndStone = false;

        public static boolean hasSelection() {
            return manualSelection && (x1 != 0 || z1 != 0 || x2 != 0 || z2 != 0);
        }

        public static void clearSelection() {
            manualSelection = false;
            x1 = x2 = y1 = y2 = z1 = z2 = 0;
            save();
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
                scanRadius = Double.parseDouble(prop.getProperty("scanRadius", "16.0"));
                pauseWhenFull = Boolean.parseBoolean(prop.getProperty("pauseWhenFull", "true"));
                highlightDrops = Boolean.parseBoolean(prop.getProperty("highlightDrops", "true"));
                onlyNetherWart = Boolean.parseBoolean(prop.getProperty("onlyNetherWart", "true"));
                forceAlongX = Boolean.parseBoolean(prop.getProperty("forceAlongX", "true"));
                targetPitch = Float.parseFloat(prop.getProperty("targetPitch", "26.0"));
                mineEnabled = Boolean.parseBoolean(prop.getProperty("mineEnabled", "false"));
                mineOre = Boolean.parseBoolean(prop.getProperty("mineOre", "true"));
                mineStone = Boolean.parseBoolean(prop.getProperty("mineStone", "true"));
                mineTuff = Boolean.parseBoolean(prop.getProperty("mineTuff", "true"));
                mineNetherrack = Boolean.parseBoolean(prop.getProperty("mineNetherrack", "false"));
                mineEndStone = Boolean.parseBoolean(prop.getProperty("mineEndStone", "false"));
            } catch (Exception ignored) {
            }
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
            prop.setProperty("scanRadius", String.valueOf(scanRadius));
            prop.setProperty("pauseWhenFull", String.valueOf(pauseWhenFull));
            prop.setProperty("highlightDrops", String.valueOf(highlightDrops));
            prop.setProperty("onlyNetherWart", String.valueOf(onlyNetherWart));
            prop.setProperty("forceAlongX", String.valueOf(forceAlongX));
            prop.setProperty("targetPitch", String.valueOf(targetPitch));
            prop.setProperty("mineEnabled", String.valueOf(mineEnabled));
            prop.setProperty("mineOre", String.valueOf(mineOre));
            prop.setProperty("mineStone", String.valueOf(mineStone));
            prop.setProperty("mineTuff", String.valueOf(mineTuff));
            prop.setProperty("mineNetherrack", String.valueOf(mineNetherrack));
            prop.setProperty("mineEndStone", String.valueOf(mineEndStone));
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
            int y = 20;

            this.addRenderableWidget(Button.builder(
                    Component.literal("扫田: " + (Config.enabled ? "§a开" : "§c关")),
                    b -> {
                        Config.enabled = !Config.enabled;
                        if (!Config.enabled) resetSweep(Minecraft.getInstance());
                        Config.save();
                        b.setMessage(Component.literal("扫田: " + (Config.enabled ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("自动挖矿(M): " + (Config.mineEnabled ? "§a开" : "§c关")),
                    b -> {
                        Config.mineEnabled = !Config.mineEnabled;
                        if (!Config.mineEnabled) stopAutoMine(Minecraft.getInstance());
                        Config.save();
                        b.setMessage(Component.literal("自动挖矿(M): " + (Config.mineEnabled ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("挖矿石(煤铁铜等): " + (Config.mineOre ? "§a开" : "§c关")),
                    b -> {
                        Config.mineOre = !Config.mineOre;
                        Config.save();
                        b.setMessage(Component.literal("挖矿石(煤铁铜等): " + (Config.mineOre ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("挖石头/圆石/深板岩: " + (Config.mineStone ? "§a开" : "§c关")),
                    b -> {
                        Config.mineStone = !Config.mineStone;
                        Config.save();
                        b.setMessage(Component.literal("挖石头/圆石/深板岩: " + (Config.mineStone ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("挖凝灰岩: " + (Config.mineTuff ? "§a开" : "§c关")),
                    b -> {
                        Config.mineTuff = !Config.mineTuff;
                        Config.save();
                        b.setMessage(Component.literal("挖凝灰岩: " + (Config.mineTuff ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("挖下界岩: " + (Config.mineNetherrack ? "§a开" : "§c关")),
                    b -> {
                        Config.mineNetherrack = !Config.mineNetherrack;
                        Config.save();
                        b.setMessage(Component.literal("挖下界岩: " + (Config.mineNetherrack ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("挖末地石: " + (Config.mineEndStone ? "§a开" : "§c关")),
                    b -> {
                        Config.mineEndStone = !Config.mineEndStone;
                        Config.save();
                        b.setMessage(Component.literal("挖末地石: " + (Config.mineEndStone ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("满包自动暂停+断点: " + (Config.pauseWhenFull ? "§a开" : "§c关")),
                    b -> {
                        Config.pauseWhenFull = !Config.pauseWhenFull;
                        Config.save();
                        b.setMessage(Component.literal("满包自动暂停+断点: " + (Config.pauseWhenFull ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("高亮可见掉落物: " + (Config.highlightDrops ? "§a开" : "§c关")),
                    b -> {
                        Config.highlightDrops = !Config.highlightDrops;
                        Config.save();
                        b.setMessage(Component.literal("高亮可见掉落物: " + (Config.highlightDrops ? "§a开" : "§c关")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("设当前为角点1(V)"),
                    b -> {
                        setPos1(Minecraft.getInstance());
                        b.setMessage(Component.literal("§a角点1已设"));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("设当前为角点2并开扫(B)"),
                    b -> {
                        setPos2(Minecraft.getInstance());
                        b.setMessage(Component.literal("§a角点2已设，开始X轴扫田"));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("清除选区"),
                    b -> {
                        Config.clearSelection();
                        plan = null;
                        currentTarget = null;
                        b.setMessage(Component.literal("§a已清除选区"));
                    }
            ).bounds(cx - 110, y, 220, 20).build());
            y += 24;

            this.addRenderableWidget(Button.builder(
                    Component.literal("完成"),
                    b -> this.onClose()
            ).bounds(cx - 110, y, 220, 20).build());
        }
    }
}
