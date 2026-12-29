package com.example.autosweep;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;

public class AutoSweepClient implements ClientModInitializer {
    private static boolean autoDriving = false;
    private static int pauseTicks = 0;

    @Override
    public void onInitializeClient() {
        Config.load();
        System.out.println("[AutoSweep] 客户端加载成功");

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (client.player != null) {
                client.player.displayClientMessage(
                        Component.literal("§a[AutoSweep] 加载成功！当前自动拾取: "
                                + (Config.enabled ? "§a开启" : "§c关闭")
                                + "§r，输入 /autosweep settings 打开设置，/autosweep on 开启"),
                        false
                );
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(
                        ClientCommands.literal("autosweep")
                                .executes(context -> {
                                    Config.enabled = !Config.enabled;
                                    Config.save();
                                    context.getSource().sendFeedback(Component.literal("AutoSweep " + (Config.enabled ? "开启" : "关闭")));
                                    if (!Config.enabled) stopAutoDrive(Minecraft.getInstance());
                                    return 1;
                                })
                                .then(ClientCommands.literal("on").executes(context -> {
                                    Config.enabled = true;
                                    Config.save();
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 开启"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("off").executes(context -> {
                                    Config.enabled = false;
                                    Config.save();
                                    stopAutoDrive(Minecraft.getInstance());
                                    context.getSource().sendFeedback(Component.literal("AutoSweep 关闭"));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("settings").executes(context -> {
                                    Minecraft client = Minecraft.getInstance();
                                    client.setScreen(new ConfigScreen());
                                    return 1;
                                }))
                )
        );

        ClientTickEvents.START_CLIENT_TICK.register((Minecraft client) -> {
            LocalPlayer player = client.player;
            if (player == null || client.level == null) return;

            if (!Config.enabled || client.gui.screen() != null || player.isSpectator() || player.isDeadOrDying()) {
                stopAutoDrive(client);
                return;
            }

            if (pauseTicks > 0) {
                pauseTicks--;
                stopAutoDrive(client);
                return;
            }

            if (player.isShiftKeyDown()
                    || client.options.keyDown.isDown()
                    || client.options.keyLeft.isDown()
                    || client.options.keyRight.isDown()
                    || (!autoDriving && client.options.keyJump.isDown())) {
                pauseTicks = 20;
                stopAutoDrive(client);
                return;
            }

            AABB area = player.getBoundingBox().inflate(Config.scanRadius, 6.0, Config.scanRadius);

            List<ItemEntity> items = client.level.getEntitiesOfClass(
                    ItemEntity.class,
                    area,
                    item -> item.isAlive()
                            && !item.getItem().isEmpty()
                            && (!Config.onlyNetherWart || item.getItem().is(Items.NETHER_WART))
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
            if (dist <= Config.stopDistance) {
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

    public static class Config {
        public static boolean enabled = false;
        public static double scanRadius = 12.0;
        public static double stopDistance = 1.25;
        public static boolean onlyNetherWart = true;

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
                scanRadius = Double.parseDouble(prop.getProperty("scanRadius", "12.0"));
                stopDistance = Double.parseDouble(prop.getProperty("stopDistance", "1.25"));
                onlyNetherWart = Boolean.parseBoolean(prop.getProperty("onlyNetherWart", "true"));
            } catch (Exception ignored) {
            }
        }

        public static void save() {
            Path p = path();
            Properties prop = new Properties();
            prop.setProperty("enabled", String.valueOf(enabled));
            prop.setProperty("scanRadius", String.valueOf(scanRadius));
            prop.setProperty("stopDistance", String.valueOf(stopDistance));
            prop.setProperty("onlyNetherWart", String.valueOf(onlyNetherWart));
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
                    Component.literal("自动拾取: " + (Config.enabled ? "§a开启" : "§c关闭")),
                    b -> {
                        Config.enabled = !Config.enabled;
                        Config.save();
                        b.setMessage(Component.literal("自动拾取: " + (Config.enabled ? "§a开启" : "§c关闭")));
                    }
            ).bounds(cx - 110, y, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("扫描半径: " + (int) Config.scanRadius + " 格"),
                    b -> {
                        if (Config.scanRadius < 24) {
                            Config.scanRadius += 4;
                        } else {
                            Config.scanRadius = 8;
                        }
                        Config.save();
                        b.setMessage(Component.literal("扫描半径: " + (int) Config.scanRadius + " 格"));
                    }
            ).bounds(cx - 110, y + 26, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("只吸地狱疣: " + (Config.onlyNetherWart ? "§a是" : "§c否")),
                    b -> {
                        Config.onlyNetherWart = !Config.onlyNetherWart;
                        Config.save();
                        b.setMessage(Component.literal("只吸地狱疣: " + (Config.onlyNetherWart ? "§a是" : "§c否")));
                    }
            ).bounds(cx - 110, y + 52, 220, 20).build());

            this.addRenderableWidget(Button.builder(
                    Component.literal("完成"),
                    b -> this.onClose()
            ).bounds(cx - 110, y + 90, 220, 20).build());
        }
    }
}
