package dev.roe.carpet.addition;

import carpet.api.settings.Rule;

public final class CarpetRoeSettings {
    private CarpetRoeSettings() {}

    @Rule(categories = "ROE")
    public static boolean fastBlockEntityTickerRemoval = false;
}
