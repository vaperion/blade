package me.vaperion.blade.bukkit;

import lombok.RequiredArgsConstructor;
import me.vaperion.blade.Blade;
import me.vaperion.blade.Blade.Builder.Binder;
import me.vaperion.blade.bukkit.argument.OfflinePlayerArgument;
import me.vaperion.blade.bukkit.argument.PlayerArgument;
import me.vaperion.blade.bukkit.container.BukkitContainer;
import me.vaperion.blade.bukkit.context.BukkitSender;
import me.vaperion.blade.bukkit.platform.BukkitLogger;
import me.vaperion.blade.command.BladeCommand;
import me.vaperion.blade.container.ContainerCreator;
import me.vaperion.blade.context.Sender;
import me.vaperion.blade.log.BladeLogger;
import me.vaperion.blade.platform.BladeConfiguration;
import me.vaperion.blade.platform.BladePlatform;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;

import java.lang.reflect.Method;
import java.util.Locale;

@RequiredArgsConstructor
public class BladeBukkitPlatform implements BladePlatform<Plugin, Server> {

    private static final Method SYNC_COMMANDS;

    static {
        Method syncCommands = null;

        try {
            Class<?> craftServerClass = Bukkit.getServer().getClass();
            syncCommands = craftServerClass.getDeclaredMethod("syncCommands");
            syncCommands.setAccessible(true);
        } catch (NoSuchMethodException ignored) {
            // Doesn't exist in 1.8
        } catch (Throwable t) {
            BladeLogger.DEFAULT.error(t, "Failed to grab CraftServer#syncCommands method.");
        }

        SYNC_COMMANDS = syncCommands;
    }

    protected final Plugin plugin;
    protected Blade blade;

    @Override
    public void ingestBlade(@NotNull Blade blade) {
        this.blade = blade;
    }

    /**
     * Whether Brigadier handles subcommand suggestion instead of Blade.
     *
     * @param rootLabel the lowercase root command label
     * @return true if Brigadier suggests the root's subcommands
     */
    public boolean brigadierSuggestsSubcommands(@NotNull String rootLabel) {
        return false;
    }

    @Override
    public @NotNull Server server() {
        return Bukkit.getServer();
    }

    @Override
    public @NotNull Plugin plugin() {
        return plugin;
    }

    @Override
    public @NotNull ContainerCreator<?> containerCreator(@NotNull BladeCommand command) {
        return BukkitContainer.CREATOR;
    }

    /**
     * Wrap a platform {@link CommandSender} into a Blade {@link Sender}.
     *
     * @param sender the platform sender
     * @return the Blade sender
     */
    @NotNull
    public Sender<CommandSender> wrapSender(@NotNull CommandSender sender) {
        return new BukkitSender(sender);
    }

    @Override
    public void configure(Blade.@NotNull Builder<Plugin, Server> builder,
                          @NotNull BladeConfiguration configuration) {
        configuration.commandQualifier(plugin.getName().toLowerCase(Locale.ROOT));
        configuration.logger(new BukkitLogger(this));

        Binder<Plugin, Server> binder = new Binder<>(builder, true);
        binder.bind(Player.class, new PlayerArgument());
        binder.bind(OfflinePlayer.class, new OfflinePlayerArgument());
    }

    @Override
    public void triggerBrigadierSync() {
        if (SYNC_COMMANDS != null) {
            try {
                SYNC_COMMANDS.invoke(Bukkit.getServer());
            } catch (Throwable t) {
                blade.logger().error(t, "Failed to invoke CraftServer#syncCommands method, Brigadier may not recognize new commands.");
            }
        }
    }

    @Override
    public void checkRegistrationThread() {
        // The command map and Paper's Brigadier tree aren't thread-safe, so changing them
        // off the server thread races with the server and fails unpredictably.
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException(
                "Commands must be registered and unregistered on the server thread, not on `"
                    + Thread.currentThread().getName() + "`."
            );
        }
    }

    @Override
    public @NotNull String convertSenderTypeToName(@NotNull Class<?> type, boolean plural) {
        if (ConsoleCommandSender.class.isAssignableFrom(type)) {
            return "console";
        } else if (Player.class.isAssignableFrom(type)) {
            return plural ? "players" : "player";
        } else {
            // Fallback
            String name = type.getSimpleName().toLowerCase(Locale.ROOT);
            return plural ? name + "s" : name;
        }
    }
}
