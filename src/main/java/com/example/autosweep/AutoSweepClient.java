package com.example.autosweep;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;

import java.util.Comparator;
import java.util.List;

public class AutoSweepClient implements ClientModInitializer {
    private static boolean enabled = false;
    private static boolean autoDriving = false;
    private static int pauseTicks = 0;

    private static final double SCAN_RADIUS = 12.0;
    private static final double PICKUP_STOP_DIST = 1.25;

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(
                        ClientCommandManager.literal("autosweep")
                                .executes(context -> {
                                    enabled = !enabled;
                                    context.getSource().sendFeedback(Component.literal("AutoSweep " + (enabled ? "开启" : "关闭")));
                                    if (!enabled) stopAutoDrive(Minecraft.getInstance());
                                    return 1;
                                })
                                .then(ClientCommandManager.literal("on").executes(context -> {
                                    enabled = true;
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 开启"));
                                    return 1;
                                }))
                                .then(ClientCommandManager.literal("off").executes(context -> {
                                    enabled = false;
                                    stopAutoDrive(Minecraft.getInstance());
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 关闭"));
                                    return 1;
                                }))
                )
        );

        ClientTickEvents.START_CLIENT_TICK.register(client -> {
            if (client.player == null || client.level == null) return;

            if (!enabled || client.screen != null || client.player.isSpectator() || client.player.isDeadOrDying()) {
                stopAutoDrive(client);
                return;
            }

            if (pauseTicks > 0) {
                pauseTicks--;
                stopAutoDrive(client);
                return;
            }

            if (client.player.isShiftKeyDown()
                    || client.options.keyDown.isDown()
                    || client.options.keyLeft.isDown()
                    || client.options.keyRight.isDown()
                    || (!autoDriving && client.options.keyJump.isDown())) {
                pauseTicks = 20;
                stopAutoDrive(client);
                return;
            }

            LocalPlayer player = client.player;
            AABB area = player.getBoundingBox().inflate(SCAN_RADIUS, 5.0, SCAN_RADIUS);

            List<ItemEntity> items = client.level.getEntitiesOfClass(
                    ItemEntity.class,
                    area,
                    item -> item.isAlive()
                            && !item.getItem().isEmpty()
                            && item.getItem().is(Items.NETHER_WART)
            );

            if (items.isEmpty()) {
                stopAutoDrive(client);
                return;
            }

            ItemEntity target = items.stream()
                    .min(Comparator.comparingDouble(item -> item.distanceToSqr(player)))
                    .orElse(null);

            if (target == null) {
                stopAutoDrive(client);
                return;
            }

            double dist = Math.sqrt(target.distanceToSqr(player));
            if (dist <= PICKUP_STOP_DIST) {
                releaseForward(client);
                return;
            }

            double dx = target.getX() - player.getX();
            double dz = target.getZ() - player.getZ();
            float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);

            float deltaYaw = Mth.wrapDegrees(targetYaw - player.getYRot());
            float step = Mth.clamp(deltaYaw, -18.0F, 18.0F);
            player.setYRot(player.getYRot() + step);

            float targetPitch = dist > 2.5 ? 25.0F : 35.0F;
            player.setXRot(player.getXRot() + Mth.clamp(targetPitch - player.getXRot(), -10.0F, 10.0F));

            client.options.keyUp.setDown(true);
            client.options.keySprint.setDown(dist > 3.0);
            autoDriving = true;

            if (player.horizontalCollision && player.onGround()) {
                client.options.keyJump.setDown(true);
            } else {
                client.options.keyJump.setDown(false);
            }
        });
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
}
