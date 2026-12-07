package net.gasharaujo.dedicatedlan;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelSummary;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class ClientScreens {
    private final Path instance;
    private final DedicatedSession session;
    private Screen buttonScreen;
    private Button button;
    private Button reconnectButton;
    private LevelSummary shownWorld;
    private DedicatedSession.Endpoint shownServer;
    private Pending<?> pending;

    ClientScreens(Path instance, ServerDistribution distribution) {
        this.instance = instance;
        this.session = new DedicatedSession(instance, distribution);
    }

    void init(Screen screen, Consumer<Button> add) {
        if (!(screen instanceof SelectWorldScreen) && !(screen instanceof JoinMultiplayerScreen)) {
            return;
        }
        if (screen instanceof JoinMultiplayerScreen && session.running() == null) {
            return;
        }
        int y = screen.height - 83;
        reserveButtonRow(screen, y);
        buttonScreen = screen;
        button = Button.builder(text("start"), pressed -> click(screen))
                .bounds(screen.width / 2 - 100, y, 200, 20).build();
        button.active = false;
        button.visible = screen instanceof SelectWorldScreen;
        shownWorld = null;
        shownServer = null;
        add.accept(button);
        reconnectButton = null;
        if (screen instanceof SelectWorldScreen) {
            reconnectButton = Button.builder(text("connect"), pressed -> reconnect(screen))
                    .bounds(screen.width / 2 + 4, y, 150, 20).build();
            reconnectButton.visible = false;
            reconnectButton.active = false;
            add.accept(reconnectButton);
        }
        updateButton();
    }

    void tick() {
        var minecraft = Minecraft.getInstance();
        // Some Minecraft versions reuse the same widgets when returning to a screen.
        if (buttonScreen != null && ScreenAccess.current(minecraft) == buttonScreen) {
            updateButton();
        }
        if (pending == null) {
            return;
        }
        var request = pending;
        request.progress().progressStage(text(request.stage().get()));
        if (!request.result().isDone()) {
            return;
        }
        pending = null;
        request.finish();
    }

    private void updateButton() {
        var active = session.running();
        LevelSummary world = active == null ? selected(buttonScreen) : null;
        if (active == shownServer && world == shownWorld) {
            return;
        }
        shownServer = active;
        shownWorld = world;
        boolean canClose = active != null && reconnectButton != null;
        button.setX(buttonScreen.width / 2 - (canClose ? 154 : 100));
        button.setY(buttonScreen.height - 83);
        button.setWidth(canClose ? 150 : 200);
        if (reconnectButton != null) {
            reconnectButton.setX(buttonScreen.width / 2 + 4);
            reconnectButton.setY(buttonScreen.height - 83);
            reconnectButton.visible = canClose;
            reconnectButton.active = canClose;
        }
        if (active != null) {
            button.setMessage(text(canClose ? "close" : "connect"));
            button.visible = true;
            button.active = true;
            Tooltip worldTooltip = Tooltip.create(Component.literal(active.worldName()));
            button.setTooltip(worldTooltip);
            if (canClose) {
                reconnectButton.setTooltip(Tooltip.create(Component.literal(active.worldName())));
            }
            return;
        }
        button.setMessage(text("start"));
        button.visible = buttonScreen instanceof SelectWorldScreen;
        button.active = eligible(world);
        button.setTooltip(world != null && !button.active ? Tooltip.create(text("unavailable")) : null);
    }

    private void click(Screen parent) {
        var active = session.running();
        if (active != null) {
            if (parent instanceof SelectWorldScreen) {
                close(parent, active);
            } else {
                Platform.connect(parent, active);
            }
            return;
        }
        LevelSummary summary = selected(parent);
        if (eligible(summary)) {
            start(parent, summary);
        }
    }

    private void reconnect(Screen parent) {
        var active = session.running();
        if (active != null) {
            Platform.connect(parent, active);
        }
    }

    private void close(Screen parent, DedicatedSession.Endpoint active) {
        Minecraft minecraft = Minecraft.getInstance();
        ProgressScreen progress = new ProgressScreen(false);
        progress.progressStartNoAbort(text("closing"));
        ScreenAccess.show(minecraft, progress);
        pending = new Pending<>(parent, progress, session.close(active), () -> "saving", "error.close", ignored -> {
            ScreenAccess.show(minecraft, parent);
            reserveButtonRow(parent, parent.height - 83);
            worldList(parent).ifPresent(WorldSelectionList::reloadWorldList);
        });
    }

    private void start(Screen parent, LevelSummary summary) {
        Minecraft minecraft = Minecraft.getInstance();
        try {
            Settings settings = Settings.load(instance);
            if (!settings.eulaAccepted()) {
                ScreenAccess.show(minecraft, new ConfirmScreen(accepted -> {
                    ScreenAccess.show(minecraft, parent);
                    if (accepted) {
                        try {
                            Settings.acceptEula(instance);
                            start(parent, summary);
                        } catch (IOException error) {
                            showError(parent, "error", error);
                        }
                    }
                }, text("eula.title"), text("eula.body"), text("eula.accept"), text("cancel")));
                return;
            }
            var source = minecraft.getLevelSource();
            Path saves = source.getBaseDir().toAbsolutePath().normalize();
            Path path = saves.resolve(summary.getLevelId()).normalize();
            if (!saves.equals(path.getParent())) {
                throw new IOException("Invalid world folder: " + summary.getLevelId());
            }
            var user = minecraft.getUser();
            var world = new DedicatedSession.World(path, summary.getLevelName(), summary.getGameMode().getName(),
                    Platform.difficulty(summary), summary.isHardcore(), summary.getSettings().allowCommands(),
                    user.getName(), user.getProfileId());
            var mods = Platform.mods();
            ProgressScreen progress = new ProgressScreen(false);
            progress.progressStartNoAbort(text("progress"));
            ScreenAccess.show(minecraft, progress);
            var result = session.start(world, settings, mods, () -> {
                try (var access = source.validateAndCreateAccess(summary.getLevelId())) {
                    Platform.prepareWorld(path, world.hostId());
                }
            });
            pending = new Pending<>(parent, progress, result, session::stage, "error",
                    endpoint -> Platform.connect(parent, endpoint));
        } catch (Exception error) {
            showError(parent, "error", error);
        }
    }

    private static void reserveButtonRow(Screen screen, int y) {
        screen.children().stream().filter(AbstractSelectionList.class::isInstance).findFirst()
                .ifPresent(list -> Platform.reserveSlot(screen, (AbstractSelectionList<?>) list, y - 4));
    }

    private static Optional<WorldSelectionList> worldList(Screen screen) {
        return screen.children().stream().filter(WorldSelectionList.class::isInstance)
                .map(WorldSelectionList.class::cast).findFirst();
    }

    private static LevelSummary selected(Screen screen) {
        return worldList(screen).flatMap(WorldSelectionList::getSelectedOpt).map(Platform::summary).orElse(null);
    }

    private static boolean eligible(LevelSummary summary) {
        return summary != null && !summary.isDisabled() && !summary.backupStatus().shouldBackup()
                && !Platform.requiresFileFixing(summary);
    }

    private static Component text(String name) {
        return Component.translatable("screen." + DedicatedLan.ID + "." + name);
    }

    private static void showError(Screen parent, String title, Throwable error) {
        Minecraft minecraft = Minecraft.getInstance();
        DedicatedLan.LOG.error("Dedicated on LAN action failed", error);
        String message = error.getMessage();
        ScreenAccess.show(minecraft, new AlertScreen(() -> ScreenAccess.show(minecraft, parent), text(title),
                Component.literal(message == null ? error.toString() : message)));
    }

    private record Pending<T>(Screen parent, ProgressScreen progress, CompletableFuture<T> result,
                              Supplier<String> stage, String errorTitle, Consumer<T> onSuccess) {
        void finish() {
            try {
                onSuccess.accept(result.join());
            } catch (CompletionException error) {
                showError(parent, errorTitle, error.getCause());
            }
        }
    }
}
