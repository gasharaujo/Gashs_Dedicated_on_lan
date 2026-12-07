package net.gasharaujo.dedicatedlan;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

final class ScreenAccess {
    private ScreenAccess() {}

    static Screen current(Minecraft minecraft) {
        return minecraft.screen;
    }

    static void show(Minecraft minecraft, Screen screen) {
        minecraft.setScreen(screen);
    }
}
