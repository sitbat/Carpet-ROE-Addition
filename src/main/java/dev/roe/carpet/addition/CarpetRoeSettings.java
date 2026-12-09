package dev.roe.carpet.addition;

import carpet.api.settings.Rule;
import dev.roe.carpet.addition.commandgui.CommandGuiFeatures;
import dev.roe.carpet.addition.peek.PeekCompatibility;

public final class CarpetRoeSettings {
    private CarpetRoeSettings() {}

    @Rule(categories = "ROE")
    public static boolean fastBlockEntityTickerRemoval = false;

    @Rule(categories = "ROE")
    public static boolean persistentAmsNoteBlockTickets = false;

    @Rule(categories = "ROE")
    public static boolean excludeFakePlayersFromPlayerLimit = false;

    @Rule(categories = {"ROE", "command"}, options = {"0", "1", "2", "3", "4", "ops", "true", "false"})
    public static String commandRealPlayer = "false";

    @Rule(categories = {"ROE", "command", "experimental"})
    public static boolean checkpointRestart = false;

    @Rule(categories = {"ROE", "experimental"})
    public static boolean checkpointBackup = false;

    @Rule(categories = {"ROE", "experimental"})
    public static boolean checkpointReplaceStop = false;

    @Rule(categories = "ROE", validators = PeekCompatibility.RuleChange.class)
    public static boolean peekCompatibility = false;

    @Rule(categories = "ROE")
    public static boolean asyncMacSystemReportHardware = false;

    @Rule(categories = {"ROE", "command"})
    public static boolean villagerTradeOnly = false;

    @Rule(categories = {"ROE", "command"}, validators = CommandGuiFeatures.InventoryRule.class)
    public static boolean commandGuiInventorySync = false;

    @Rule(categories = "ROE", validators = CommandGuiFeatures.CatalogueRule.class)
    public static boolean commandGuiRuleCatalog = false;
}
