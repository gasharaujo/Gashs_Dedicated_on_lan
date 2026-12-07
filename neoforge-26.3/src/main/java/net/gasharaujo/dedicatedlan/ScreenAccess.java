package net.gasharaujo.dedicatedlan;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

final class ScreenAccess {
    private ScreenAccess() {}

    static Screen current(Minecraft minecraft) {
        return minecraft.gui.screen();
    }

    static void show(Minecraft minecraft, Screen screen) {
        minecraft.gui.setScreen(screen);
    }
}
