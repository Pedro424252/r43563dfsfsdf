package com.example.kristal;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class Kristal implements ClientModInitializer {
    private static final int SPAWN_WAIT_TICKS = 25;
    private static final int HIT_RETRY_TICKS = 20;

    private static boolean autoCrystalEnabled = true;
    private static boolean autoAnchorEnabled = true;
    private static boolean autoTotemEnabled = true;
    private static int totemLockTicks = 0;

    private record ServerPlaced(ServerWorld world, ServerPlayerEntity player, BlockPos pos, int hitsLeft) {
        ServerPlaced nextHit() {
            return new ServerPlaced(world, player, pos, hitsLeft - 1);
        }
    }

    private record ClientPlaced(ClientWorld world, BlockPos pos, int waitTicks, int hitsLeft) {
        ClientPlaced tickWait() {
            return new ClientPlaced(world, pos, waitTicks - 1, hitsLeft);
        }

        ClientPlaced tickHit() {
            return new ClientPlaced(world, pos, waitTicks, hitsLeft - 1);
        }
    }

    private enum AnchorStep {
        SWITCH_GLOWSTONE,
        CHARGE_ANCHOR,
        SWITCH_TOTEM,
        DETONATE_ANCHOR
    }

    private static class AnchorTask {
        final BlockPos pos;
        final Direction side;
        AnchorStep step = AnchorStep.SWITCH_GLOWSTONE;
        int waitSpawnTicks = 12;
        int timeoutTicks = 45;

        AnchorTask(BlockPos pos, Direction side) {
            this.pos = pos;
            this.side = side;
        }
    }

    private record ModuleEntry(String name, String description, BooleanSupplier getter, Consumer<Boolean> setter) {
        boolean isEnabled() {
            return getter.getAsBoolean();
        }

        void toggle() {
            setter.accept(!isEnabled());
        }
    }

    private final List<ServerPlaced> serverQueue = new ArrayList<>();
    private final List<ClientPlaced> clientQueue = new ArrayList<>();
    private AnchorTask activeAnchorTask = null;

    private static final KeyBinding.Category CATEGORY =
            KeyBinding.Category.create(Identifier.of("kristal", "main"));

    private static KeyBinding MENU_KEY;

    private static boolean allowServer(MinecraftServer server) {
        return server != null;
    }

    @Override
    public void onInitializeClient() {
        MENU_KEY = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.kristal.menu", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_P, CATEGORY));

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!player.getEntityWorld().isClient()) return ActionResult.PASS;

            BlockPos clickedPos = hit.getBlockPos();

            // Auto Anchor: Respawn Anchor yerleştirildiği anda hedef konumu kuyruğa al
            if (autoAnchorEnabled && world instanceof ClientWorld && player.getStackInHand(hand).isOf(Items.RESPAWN_ANCHOR)) {
                BlockPos placedPos = clickedPos.offset(hit.getSide());
                activeAnchorTask = new AnchorTask(placedPos, hit.getSide().getOpposite());
            }

            // Auto Crystal
            if (autoCrystalEnabled && player.getStackInHand(hand).isOf(Items.END_CRYSTAL)) {
                if (world.getBlockState(clickedPos).isOf(Blocks.OBSIDIAN) || world.getBlockState(clickedPos).isOf(Blocks.BEDROCK)) {
                    BlockPos above = clickedPos.up();
                    if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp && allowServer(sw.getServer())) {
                        serverQueue.add(new ServerPlaced(sw, sp, above, HIT_RETRY_TICKS));
                    } else if (world instanceof ClientWorld cw) {
                        clientQueue.add(new ClientPlaced(cw, above, SPAWN_WAIT_TICKS, HIT_RETRY_TICKS));
                    }
                }
            }

            return ActionResult.PASS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (!autoCrystalEnabled) {
                serverQueue.clear();
                return;
            }

            List<ServerPlaced> nextServer = new ArrayList<>();
            for (ServerPlaced p : serverQueue) {
                if (p.world().getServer() != server || !allowServer(server)) continue;

                List<EndCrystalEntity> crystals = p.world().getEntitiesByClass(
                        EndCrystalEntity.class, new Box(p.pos()).expand(0.75), e -> e.isAlive()
                );

                boolean anyAlive = false;
                for (EndCrystalEntity c : crystals) {
                    c.damage(p.world(), p.world().getDamageSources().playerAttack(p.player()), 1.0F);
                    if (!c.isRemoved()) {
                        c.kill(p.world());
                    }
                    if (!c.isRemoved() && c.isAlive()) {
                        anyAlive = true;
                    }
                }

                if (anyAlive && p.hitsLeft() > 1) {
                    nextServer.add(p.nextHit());
                }
            }
            serverQueue.clear();
            serverQueue.addAll(nextServer);
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.options == null) return;

            if (totemLockTicks > 0) {
                totemLockTicks--;
                if (client.currentScreen instanceof HandledScreen<?>) {
                    client.setScreen(null);
                }
            }

            while (MENU_KEY.wasPressed()) {
                if (client.currentScreen instanceof MeteorMenuScreen) {
                    client.setScreen(null);
                } else if (client.player != null) {
                    client.setScreen(new MeteorMenuScreen(List.of(
                            new ModuleEntry(
                                    "Auto Crystal",
                                    "Kristali koyunca patlayana kadar zorlar",
                                    () -> autoCrystalEnabled,
                                    v -> autoCrystalEnabled = v
                            ),
                            new ModuleEntry(
                                    "Auto Anchor",
                                    "Anchor koyulduğu an doldurup patlatır",
                                    () -> autoAnchorEnabled,
                                    v -> autoAnchorEnabled = v
                            ),
                            new ModuleEntry(
                                    "Auto Totem",
                                    "Anında yan ele alır, envanteri kilitler",
                                    () -> autoTotemEnabled,
                                    v -> autoTotemEnabled = v
                            )
                    )));
                }
            }

            if (client.player == null || client.interactionManager == null || client.world == null) {
                clientQueue.clear();
                activeAnchorTask = null;
                totemLockTicks = 0;
                return;
            }

            tickAutoTotem(client);
            tickAutoAnchor(client);
            tickAutoCrystal(client);
        });
    }

    private void tickAutoTotem(MinecraftClient client) {
        if (!autoTotemEnabled) {
            totemLockTicks = 0;
            return;
        }

        if (client.player.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
            return;
        }

        PlayerInventory inv = client.player.getInventory();
        int handlerSlot = findTotemInPlayerScreen(inv);
        if (handlerSlot == -1) return;

        totemLockTicks = 3;
        if (client.currentScreen instanceof HandledScreen<?>) {
            client.setScreen(null);
        }

        if (client.player.playerScreenHandler instanceof PlayerScreenHandler handler) {
            client.interactionManager.clickSlot(
                    handler.syncId,
                    handlerSlot,
                    40,
                    SlotActionType.SWAP,
                    client.player
            );
        }
    }

    private void tickAutoAnchor(MinecraftClient client) {
        if (!autoAnchorEnabled) {
            activeAnchorTask = null;
            return;
        }

        if (activeAnchorTask == null) return;

        if (--activeAnchorTask.timeoutTicks <= 0) {
            activeAnchorTask = null;
            return;
        }

        // Anchor bloğunun sunucu/istemci tarafında yerleşmesini bekle
        if (!client.world.getBlockState(activeAnchorTask.pos).isOf(Blocks.RESPAWN_ANCHOR)) {
            if (--activeAnchorTask.waitSpawnTicks <= 0) {
                activeAnchorTask = null;
            }
            return;
        }

        PlayerInventory inv = client.player.getInventory();
        BlockHitResult hitResult = new BlockHitResult(
                Vec3d.ofCenter(activeAnchorTask.pos),
                activeAnchorTask.side,
                activeAnchorTask.pos,
                false
        );

        switch (activeAnchorTask.step) {
            case SWITCH_GLOWSTONE -> {
                int glowSlot = findHotbarItem(inv, Items.GLOWSTONE);
                if (glowSlot != -1) {
                    inv.setSelectedSlot(glowSlot);
                }
                activeAnchorTask.step = AnchorStep.CHARGE_ANCHOR;
            }
            case CHARGE_ANCHOR -> {
                if (client.player.getMainHandStack().isOf(Items.GLOWSTONE)) {
                    client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hitResult);
                    client.player.swingHand(Hand.MAIN_HAND);
                }
                activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
            }
            case SWITCH_TOTEM -> {
                int totemSlot = findHotbarItem(inv, Items.TOTEM_OF_UNDYING);
                if (totemSlot != -1) {
                    inv.setSelectedSlot(totemSlot);
                }
                activeAnchorTask.step = AnchorStep.DETONATE_ANCHOR;
            }
            case DETONATE_ANCHOR -> {
                client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hitResult);
                client.player.swingHand(Hand.MAIN_HAND);
                activeAnchorTask = null;
            }
        }
    }

    private void tickAutoCrystal(MinecraftClient client) {
        if (!autoCrystalEnabled || client.isInSingleplayer()) {
            clientQueue.clear();
            return;
        }

        List<ClientPlaced> nextClient = new ArrayList<>();
        for (ClientPlaced p : clientQueue) {
            if (client.world != p.world()) continue;

            List<EndCrystalEntity> crystals = p.world().getEntitiesByClass(
                    EndCrystalEntity.class, new Box(p.pos()).expand(0.85), e -> e.isAlive()
            );

            if (!crystals.isEmpty()) {
                for (EndCrystalEntity target : crystals) {
                    if (target.isRemoved()) continue;
                    client.interactionManager.attackEntity(client.player, target);
                }
                client.player.swingHand(Hand.MAIN_HAND);

                if (p.hitsLeft() > 1) {
                    nextClient.add(p.tickHit());
                }
            } else if (p.waitTicks() > 0) {
                nextClient.add(p.tickWait());
            }
        }
        clientQueue.clear();
        clientQueue.addAll(nextClient);
    }

    private static int findHotbarItem(PlayerInventory inv, Item item) {
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(item)) {
                return i;
            }
        }
        return -1;
    }

    private static int findTotemInPlayerScreen(PlayerInventory inv) {
        for (int i = 9; i < 36; i++) {
            if (inv.getStack(i).isOf(Items.TOTEM_OF_UNDYING)) {
                return i;
            }
        }
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(Items.TOTEM_OF_UNDYING)) {
                return 36 + i;
            }
        }
        return -1;
    }

    private static final class MeteorMenuScreen extends Screen {
        private static final int PANEL_WIDTH = 216;
        private static final int HEADER_HEIGHT = 24;
        private static final int MODULE_HEIGHT = 32;
        private static final int START_X = 24;
        private static final int START_Y = 28;

        private final List<ModuleEntry> modules;
        private boolean wasMouseDown = false;

        private MeteorMenuScreen(List<ModuleEntry> modules) {
            super(Text.literal("Kristal Menu"));
            this.modules = modules;
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            long windowHandle = MinecraftClient.getInstance().getWindow().getHandle();
            boolean isMouseDown = GLFW.glfwGetMouseButton(windowHandle, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;

            if (isMouseDown && !wasMouseDown) {
                handleLeftClick(mouseX, mouseY);
            }
            wasMouseDown = isMouseDown;

            context.fill(0, 0, this.width, this.height, 0x88090B10);

            int totalHeight = HEADER_HEIGHT + (modules.size() * MODULE_HEIGHT) + 6;

            context.fill(START_X, START_Y, START_X + PANEL_WIDTH, START_Y + totalHeight, 0xE612151C);
            context.fill(START_X, START_Y, START_X + PANEL_WIDTH, START_Y + 2, 0xFF9B5DE5);
            drawBorder(context, START_X, START_Y, PANEL_WIDTH, totalHeight, 0xFF252A36);

            context.drawTextWithShadow(this.textRenderer, Text.literal("KRISTAL // MENU"), START_X + 10, START_Y + 8, 0xFFFFFF);
            context.drawTextWithShadow(this.textRenderer, Text.literal("[P]"), START_X + PANEL_WIDTH - 26, START_Y + 8, 0xFF9B5DE5);

            int currentY = START_Y + HEADER_HEIGHT;
            for (ModuleEntry mod : modules) {
                boolean hovered = mouseX >= START_X + 4 && mouseX <= START_X + PANEL_WIDTH - 4
                        && mouseY >= currentY && mouseY <= currentY + MODULE_HEIGHT - 2;
                boolean active = mod.isEnabled();

                int rowBg = active
                        ? (hovered ? 0xFF3A225A : 0xFF2B1944)
                        : (hovered ? 0xFF1E2330 : 0xFF171B24);

                context.fill(START_X + 4, currentY, START_X + PANEL_WIDTH - 4, currentY + MODULE_HEIGHT - 2, rowBg);
                if (active) {
                    context.fill(START_X + 4, currentY, START_X + 7, currentY + MODULE_HEIGHT - 2, 0xFF9B5DE5);
                }

                context.drawTextWithShadow(
                        this.textRenderer,
                        Text.literal(mod.name()),
                        START_X + 13,
                        currentY + 5,
                        active ? 0xFFD8B4FE : 0xFFE5E7EB
                );
                context.drawTextWithShadow(
                        this.textRenderer,
                        Text.literal(mod.description()),
                        START_X + 13,
                        currentY + 17,
                        0xFF9CA3AF
                );

                String status = active ? "ON" : "OFF";
                int statusColor = active ? 0xFF4ADE80 : 0xFFF87171;
                context.drawTextWithShadow(
                        this.textRenderer,
                        Text.literal(status),
                        START_X + PANEL_WIDTH - 12 - this.textRenderer.getWidth(status),
                        currentY + 11,
                        statusColor
                );

                currentY += MODULE_HEIGHT;
            }

            super.render(context, mouseX, mouseY, delta);
        }

        private void handleLeftClick(int mouseX, int mouseY) {
            int currentY = START_Y + HEADER_HEIGHT;
            for (ModuleEntry mod : modules) {
                if (mouseX >= START_X + 4 && mouseX <= START_X + PANEL_WIDTH - 4
                        && mouseY >= currentY && mouseY <= currentY + MODULE_HEIGHT - 2) {
                    mod.toggle();
                    return;
                }
                currentY += MODULE_HEIGHT;
            }
        }

        @Override
        public boolean shouldPause() {
            return false;
        }

        private static void drawBorder(DrawContext context, int x, int y, int width, int height, int color) {
            context.fill(x, y, x + width, y + 1, color);
            context.fill(x, y + height - 1, x + width, y + height, color);
            context.fill(x, y, x + 1, y + height, color);
            context.fill(x + width - 1, y, x + width, y + height, color);
        }
    }
}