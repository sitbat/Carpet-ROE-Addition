package dev.roe.carpet.addition.commandgui.inventory;

import carpet.CarpetServer;
import carpet.api.settings.SettingsManager;
import com.mojang.logging.LogUtils;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.OldUsersConverter;
import org.slf4j.Logger;

/** Executes only the native commands the requesting player could execute. */
final class InventorySupplyActions {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Pattern NUMBERED_BOT = Pattern.compile("([A-Za-z0-9_]*_)([1-9][0-9]{0,9})");
    private static final int ACCEPTED = 0;
    private static final int ALREADY_ONLINE = 1;
    private static final int DENIED = 2;

    private record Affix(String rule, boolean prefix, boolean ignoreCase) {}

    private static final List<Affix> AFFIXES = List.of(
            new Affix("fakePlayerPrefixName", true, true),
            new Affix("fakePlayerNamePrefix", true, false),
            new Affix("fakePlayerSuffixName", false, true),
            new Affix("fakePlayerNameSuffix", false, false));

    private enum Action { DIRECT, SPAWN_AT, ORG_AT, MOVE_TO }

    private InventorySupplyActions() {}

    static InventoryPolicy.SupplyResult execute(MinecraftServer server, InventoryPolicy policy, ServerPlayer requester,
                                               InventoryPolicy.SupplyRequest request) {
        try {
            return executeChecked(server, policy, requester, request);
        } catch (Denied error) {
            return new InventoryPolicy.SupplyResult(DENIED, error.getMessage());
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            LOGGER.warn("Could not execute a Command-GUI supply action", error);
            return new InventoryPolicy.SupplyResult(DENIED, "服务端无法执行本次取货，请查看日志");
        }
    }

    private static InventoryPolicy.SupplyResult executeChecked(MinecraftServer server, InventoryPolicy policy,
                                                               ServerPlayer requester, InventoryPolicy.SupplyRequest request)
            throws Denied, ReflectiveOperationException {
        if (!server.isSameThread() || !policy.canView(requester)) {
            throw new Denied("没有服务器库存查看权限");
        }
        if (!policy.blacklistReady()) {
            throw new Denied("服务端取货黑名单尚未就绪");
        }
        String name = request.name();
        if (request.request() == null || request.holder() == null || !InventoryPolicy.validName(name)) {
            throw new Denied("无效的假人游戏 ID 或请求编号");
        }
        if (policy.blacklistedNames().contains(name)) {
            throw new Denied(name + " 已列入取货黑名单");
        }
        if (request.holder().equals(requester.getUUID()) || !name.equals(policy.trustedName(request.holder()))) {
            throw new Denied("游戏 ID 或 UUID 与服务端假人名册不符");
        }
        if (request.action() < 0 || request.action() >= Action.values().length) {
            throw new Denied("未知的取货操作");
        }
        Action action = Action.values()[request.action()];
        var players = server.getPlayerList();
        ServerPlayer online = players.getPlayer(request.holder());
        if (players.getPlayer(name) != online || online != null && (!policy.isTrustedFake(online)
                || !name.equals(online.getGameProfile().name()))) {
            throw new Denied("当前在线玩家与登记的假人不一致");
        }
        String dimension = requester.level().dimension().identifier().toString();
        if (request.dimension() == null || !request.dimension().isEmpty() && !dimension.equals(request.dimension())) {
            throw new Denied("玩家已切换维度，请重新取货");
        }
        CommandSourceStack source = requester.createCommandSourceStack();
        if (action == Action.DIRECT && online != null) {
            requireCommand(server, source, "player", "没有召唤权限");
            return new InventoryPolicy.SupplyResult(ALREADY_ONLINE, "");
        }
        if (action == Action.MOVE_TO && online == null || action != Action.MOVE_TO && online != null) {
            throw new Denied("假人上线状态已变化，请重新取货");
        }
        if (online == null) {
            requireCommand(server, source, "player", "没有召唤权限");
            boolean stableName = action == Action.ORG_AT ? orgKeepsName(name) : carpetKeepsName(name);
            if (!stableName) {
                throw new Denied("当前假人命名规则会改变游戏 ID " + name);
            }
            if (policy.blacklistedNames().stream().anyMatch(name::equalsIgnoreCase)) {
                checkCaseVariant(server, name, request.holder());
            }
        }

        String command;
        if (action == Action.DIRECT) {
            command = "player " + name + " spawn";
        } else {
            String position = validPosition(requester, request, dimension);
            command = switch (action) {
                case SPAWN_AT -> "player " + name + " spawn at " + position + " facing "
                        + decimal(requester.getYRot()) + " " + decimal(requester.getXRot()) + " in " + dimension;
                case ORG_AT -> orgCommand(server, source, name, position);
                case MOVE_TO -> teleportCommand(server, source, requester, online, position, dimension);
                case DIRECT -> throw new IllegalStateException("Direct recall does not use an explicit position");
            };
        }
        boolean[] accepted = new boolean[1];
        var attributed = source.withCallback((ok, result) -> accepted[0] |= ok && result > 0);
        server.getCommands().performPrefixedCommand(attributed, command);
        if (!accepted[0]) {
            throw new Denied("服务端未执行取货召集，请检查指令权限或目标状态");
        }
        return new InventoryPolicy.SupplyResult(ACCEPTED, "");
    }

    private static String validPosition(ServerPlayer requester, InventoryPolicy.SupplyRequest request, String dimension)
            throws Denied {
        double x = request.x();
        double y = request.y();
        double z = request.z();
        if (!dimension.equals(request.dimension()) || !bounded(x, 30_000_000) || !bounded(y, 20_000_000)
                || !bounded(z, 30_000_000) || !requester.level().isInWorldBounds(BlockPos.containing(x, y, z))) {
            throw new Denied("取货落点与当前维度不符或超出世界范围");
        }
        return decimal(x) + " " + decimal(y) + " " + decimal(z);
    }

    private static boolean bounded(double value, int max) {
        return Double.isFinite(value) && Math.abs(value) <= max;
    }

    private static String decimal(double value) {
        // The decimal point prevents Brigadier from adding a half-block to integer X/Z coordinates.
        String decimal = BigDecimal.valueOf(value).toPlainString();
        return decimal.contains(".") ? decimal : decimal + ".0";
    }

    private static String orgCommand(MinecraftServer server, CommandSourceStack source, String name, String position)
            throws Denied {
        requireCommand(server, source, "playerManager", "服务端未开放编号假人的批量召回");
        var number = NUMBERED_BOT.matcher(name);
        if (!number.matches() || Long.parseLong(number.group(2)) >= Integer.MAX_VALUE) {
            throw new Denied("该游戏 ID 不能使用编号假人召回");
        }
        return "playerManager batch " + number.group(1) + " " + number.group(2) + " " + number.group(2)
                + " spawn " + position;
    }

    private static String teleportCommand(MinecraftServer server, CommandSourceStack source, ServerPlayer requester,
                                          ServerPlayer target, String position, String dimension) throws Denied {
        String root = permitted(server, source, "tp") ? "tp" : "teleport";
        requireCommand(server, source, root, "没有传送权限");
        String command = root + " " + target.getUUID() + " " + position;
        if (target.level() == requester.level()) {
            return command;
        }
        requireCommand(server, source, "execute", "没有跨维度传送权限");
        return "execute in " + dimension + " run " + command;
    }

    private static void requireCommand(MinecraftServer server, CommandSourceStack source, String root, String reason)
            throws Denied {
        if (!permitted(server, source, root)) {
            throw new Denied(reason);
        }
    }

    private static boolean permitted(MinecraftServer server, CommandSourceStack source, String root) {
        var command = server.getCommands().getDispatcher().getRoot().getChild(root);
        return command != null && command.canUse(source);
    }

    private static void checkCaseVariant(MinecraftServer server, String name, UUID expected) throws Denied {
        UUID offlineId = UUIDUtil.createOfflinePlayerUUID(name);
        UUID resolved = OldUsersConverter.convertMobOwnerIfNecessary(server, name);
        if (resolved == null) {
            resolved = offlineId;
        }
        if (!expected.equals(resolved) || !offlineId.equals(resolved)
                && server.services().nameToIdCache().get(resolved).filter(profile -> name.equals(profile.name())).isEmpty()) {
            throw new Denied("服务端无法按取货黑名单要求区分这两个大小写游戏 ID");
        }
    }

    private static boolean carpetKeepsName(String name) {
        var managers = new ArrayList<SettingsManager>();
        CarpetServer.forEachManager(managers::add);
        for (SettingsManager manager : managers) {
            for (Affix affix : AFFIXES) {
                var setting = manager.getCarpetRule(affix.rule());
                if (setting == null) {
                    continue;
                }
                String text = String.valueOf(setting.value());
                if (!text.isEmpty() && !text.equals("#none")
                        && !name.regionMatches(affix.ignoreCase(), affix.prefix() ? 0 : name.length() - text.length(),
                        text, 0, text.length())) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean orgKeepsName(String name) throws ReflectiveOperationException {
        Class<?> names = Class.forName("boat.carpetorgaddition.util.PlayerUtils");
        String prefixed = (String) names.getMethod("appendNamePrefix", String.class).invoke(null, name);
        return name.equals(names.getMethod("appendNameSuffix", String.class).invoke(null, prefixed));
    }

    private static final class Denied extends Exception {
        Denied(String message) {
            super(message);
        }
    }
}
